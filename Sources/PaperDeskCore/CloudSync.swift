import Foundation

public enum CloudSyncError: LocalizedError {
    case versionChanged
    public var errorDescription: String? { "其他设备刚刚更新了书库，稍后将重新合并。" }
}

/// Per-library, per-destination reconciliation state. Never part of the uploaded snapshot.
private struct SyncState: Codable {
    var version = ""
    var digest = ""
    var aliases: [String: String] = [:] // remote folder ID -> local folder ID
    var folders: [String: LibraryFolder] = [:]
    var locations: [String: String] = [:]
    var pages: [String: Int] = [:]
    var notes: [String: String] = [:] // content signature -> local note ID
}

public struct CloudSyncResult: Sendable {
    public let version: String
    public let uploaded: Bool
    public let changed: Bool
    public let papers: Int
    public let folders: Int
    public let notes: Int
}

public enum CloudSync {
    private static func noteKey(_ note: ReadingNote, hash: String) throws -> String {
        var value = note
        value.documentID = hash
        value.id = ""
        value.createdAt = .distantPast
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.sortedKeys]
        return CloudArchive.fingerprint(try encoder.encode(value))
    }

    // Android and Mac allocate different local IDs, filenames and timestamps for the same PDF.
    // Compare content rather than regenerating a version on every poll or document open.
    private static func digest(_ value: CloudSnapshot) throws -> String {
        var rows = [[String]]()
        for folder in value.folders.sorted(by: { $0.id < $1.id }) {
            rows.append([folder.id, folder.parentID ?? "", folder.name])
        }
        for paper in value.papers.sorted(by: { $0.document.fingerprint < $1.document.fingerprint }) {
            let doc = paper.document
            let notes = try paper.notes.map { try noteKey($0, hash: doc.fingerprint) }.sorted()
            rows.append([doc.fingerprint, doc.title, doc.folderID ?? "", String(doc.currentPage),
                         doc.sourceURL ?? "", doc.arxiv?.id ?? ""] + notes)
        }
        return CloudArchive.fingerprint(try JSONEncoder().encode(rows))
    }

    @MainActor
    public static func run(repository: DocumentRepository, root: String, destination: String,
                           storage: any CloudStorage, progress: CloudTransfer.Progress) async throws -> CloudSyncResult {
        let root = try BaiduPath.root(root)
        let key = CloudArchive.fingerprint(try JSONEncoder().encode([destination, root]))
        let db = repository.database
        let previous = try db.syncState(key).map { try JSONDecoder().decode(SyncState.self, from: $0) } ?? SyncState()
        let latest = try await CloudTransfer.snapshots(root: root, storage: storage).first
        let version = latest?.name ?? ""
        try Task.checkCancellation()
        let initial = try CloudArchive.capture(repository: repository)
        if previous.version == version, try digest(initial) == previous.digest {
            return CloudSyncResult(version: version, uploaded: false, changed: false, papers: initial.papers.count,
                                   folders: initial.folders.count, notes: initial.noteCount)
        }

        let temp = repository.root.appending(path: ".sync-" + UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: temp) }
        var remote = CloudSnapshot(folders: [], papers: [])
        var downloaded: [String: URL] = [:]
        if let latest {
            remote = try await CloudTransfer.catalog(latest, root: root, into: temp, storage: storage)
            let local = Set(initial.papers.map { $0.document.fingerprint })
            let missing = remote.papers.filter { !local.contains($0.document.fingerprint) }
            downloaded = try await CloudTransfer.fetchObjects(missing, root: root, into: temp, localFiles: [:], storage: storage, progress: progress)
        }
        try Task.checkCancellation()
        // Re-read local state after all awaits. Imports or edits made during downloads must survive.
        let before = try CloudArchive.capture(repository: repository)
        var next = SyncState()
        var merged = try merge(remote, into: repository, local: before, downloaded: downloaded, previous: previous, next: &next)
        let changed = try digest(before) != next.digest
        let upload = try digest(merged) != digest(remote)
        if upload {
            // Android picks the greatest snapshot filename. Avoid two same-second UUIDs
            // sorting in the opposite order to the writes, including an empty prior snapshot.
            if let stamp = Int64(version.prefix(while: { $0.isNumber })) {
                guard stamp < 253_402_300_799 else { throw PaperDeskError.message("云端版本时间异常，请检查备份。") }
                merged.createdAt = max(Date(), Date(timeIntervalSince1970: TimeInterval(stamp + 1)))
            }
            let files = Dictionary(uniqueKeysWithValues: try db.documents().map { ($0.fingerprint, repository.url(for: $0)) })
            try await CloudTransfer.save(merged, files: files, root: root, storage: storage, expectedLatest: version, progress: progress)
        }
        next.version = upload ? merged.filename : version
        try db.saveSyncState(JSONEncoder().encode(next), destination: key)
        return CloudSyncResult(version: next.version, uploaded: upload, changed: changed, papers: merged.papers.count,
                               folders: merged.folders.count, notes: merged.noteCount)
    }

    @MainActor
    private static func merge(_ remote: CloudSnapshot, into repository: DocumentRepository, local: CloudSnapshot,
                              downloaded: [String: URL], previous: SyncState, next: inout SyncState) throws -> CloudSnapshot {
        let db = repository.database
        let callback = db.onLibraryChange
        db.onLibraryChange = nil
        defer { db.onLibraryChange = callback }
        var installed: [URL] = []
        do {
            return try db.transaction {
                var folders = local.folders
                for entry in FolderHierarchy(remote.folders).entries {
                    var folder = entry.folder
                    let cloudID = folder.id
                    folder.parentID = folder.parentID.flatMap { next.aliases[$0] }
                    let linked = previous.aliases[cloudID] ?? cloudID
                    if let index = folders.firstIndex(where: { $0.id == linked }) {
                        let current = folders[index]
                        folder.id = current.id
                        if previous.folders[current.id] == current,
                           current.name != folder.name || current.parentID != folder.parentID {
                            try db.save(folder)
                            folders[index] = folder
                        }
                    } else if let sibling = folders.first(where: {
                        $0.parentID == folder.parentID && FolderHierarchy.namesEqual($0.name, folder.name)
                    }) {
                        folder.id = sibling.id
                    } else {
                        try db.save(folder)
                        folders.append(folder)
                    }
                    guard !next.aliases.values.contains(folder.id) else {
                        throw PaperDeskError.message("云端文件夹与本机目录重名，请检查目录后重试。")
                    }
                    next.aliases[cloudID] = folder.id
                }
                let existing = Dictionary(uniqueKeysWithValues: local.papers.map { ($0.document.fingerprint, $0) })
                var preserved: [String: [ReadingNote]] = [:]
                for cloud in remote.papers {
                    try Task.checkCancellation()
                    let hash = cloud.document.fingerprint
                    let folderID = cloud.document.folderID.flatMap { next.aliases[$0] }
                    let original = existing[hash]
                    var doc = original?.document ?? cloud.document
                    if let original {
                        guard original.byteCount == cloud.byteCount, doc.pageCount == cloud.document.pageCount else {
                            throw PaperDeskError.message("论文与云端记录不一致，请先检查 PDF。")
                        }
                        // Remote moves apply only if the user hasn't independently moved this paper.
                        if previous.locations[hash] == (doc.folderID ?? "") || (previous.locations[hash] == nil && doc.folderID == nil) {
                            doc.folderID = folderID
                        }
                        doc.sourceURL = doc.sourceURL ?? cloud.document.sourceURL
                        doc.arxiv = doc.arxiv ?? cloud.document.arxiv
                        if doc != original.document { try db.save(doc) }
                    } else {
                        guard let staged = downloaded[hash] else { throw CloudSyncError.versionChanged }
                        // Never use remote filenames as paths, even for a validated archive.
                        doc.id = UUID().uuidString
                        doc.filename = doc.id + ".pdf"
                        doc.folderID = folderID
                        let target = repository.url(for: doc)
                        try FileManager.default.moveItem(at: staged, to: target)
                        installed.append(target)
                        try db.save(doc)
                    }
                    let localNotes = original?.notes ?? []
                    var present = Set(try localNotes.map { try noteKey($0, hash: hash) })
                    for var note in cloud.notes {
                        let signature = try noteKey(note, hash: hash)
                        guard present.insert(signature).inserted else { continue }
                        if let localID = previous.notes[signature] {
                            // Keep removed content in the cloud, without undoing a local edit on every poll.
                            if !localNotes.contains(where: { $0.id == localID }) {
                                preserved[hash, default: []].append(note)
                                next.notes[signature] = localID
                            }
                            continue
                        }
                        note.documentID = doc.id
                        note.id = UUID().uuidString
                        try db.save(note)
                    }
                }
                var output = try CloudArchive.capture(repository: repository)
                next.digest = try digest(output)
                next.folders = Dictionary(uniqueKeysWithValues: output.folders.map { ($0.id, $0) })
                let aliases = Dictionary(uniqueKeysWithValues: next.aliases.map { ($1, $0) })
                let cloudPapers = Dictionary(uniqueKeysWithValues: remote.papers.map { ($0.document.fingerprint, $0) })
                for index in output.folders.indices {
                    let folder = output.folders[index]
                    output.folders[index].id = aliases[folder.id] ?? folder.id
                    output.folders[index].parentID = folder.parentID.map { aliases[$0] ?? $0 }
                    next.aliases[output.folders[index].id] = folder.id
                }
                for index in output.papers.indices {
                    var paper = output.papers[index]
                    let hash = paper.document.fingerprint
                    next.locations[hash] = paper.document.folderID ?? ""
                    next.pages[hash] = paper.document.currentPage
                    paper.document.folderID = paper.document.folderID.map { aliases[$0] ?? $0 }
                    if let cloud = cloudPapers[hash] {
                        paper.document.id = cloud.document.id
                        if previous.pages[hash] == nil || previous.pages[hash] == paper.document.currentPage {
                            paper.document.currentPage = cloud.document.currentPage
                        }
                    }
                    for note in paper.notes {
                        next.notes[try noteKey(note, hash: hash)] = note.id
                    }
                    paper.notes += preserved[hash] ?? []
                    for i in paper.notes.indices {
                        paper.notes[i].documentID = paper.document.id
                    }
                    output.papers[index] = paper
                }
                try output.validate()
                try Task.checkCancellation()
                return output
            }
        } catch {
            for file in installed { try? FileManager.default.removeItem(at: file) }
            throw error
        }
    }
}
