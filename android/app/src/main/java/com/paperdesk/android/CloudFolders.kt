package com.paperdesk.android

import org.json.JSONObject

/** Resolve the complete tree before applying any changes. Keep SQLite IDs stable for
 * existing papers, open folder pickers and downloads already in progress. */
internal object CloudFolders {
    data class Match(val source: JSONObject, val folder: Folder)

    fun resolve(local: List<Folder>, links: Map<String, String>, ordered: List<JSONObject>): List<Match> {
        val byId = local.associateBy { it.id.lowercase() }
        val identities = mutableMapOf<String, String>()
        // Reserve identities before matching paths. A renamed folder's old name may
        // already belong to a new cloud folder, even earlier in the same snapshot.
        for (source in ordered) {
            val id = source.getString("id")
            byId[id.lowercase()]?.let { identities[id] = it.id }
        }
        val reserved = identities.values.toMutableSet()
        val aliases = links.entries.associate { (localId, remoteId) -> remoteId.lowercase() to localId }
        for (source in ordered) {
            val id = source.getString("id")
            if (id in identities) continue
            val linked = aliases[id.lowercase()] ?: continue
            if (linked.lowercase() in byId && reserved.add(linked)) identities[id] = linked
        }
        val available = local.filterNot { it.id in reserved }.associateBy { it.parentId to FolderRules.nameKey(it.name) }.toMutableMap()
        val matches = ordered.map { source ->
            val id = source.getString("id")
            val parent = source.optional("parentID")?.let { identities.getValue(it) }
            val name = source.getString("name")
            val localId = identities[id] ?: available.remove(parent to FolderRules.nameKey(name))?.id ?: id
            identities[id] = localId
            Match(source, Folder(localId, name, parent))
        }
        val result = local.associateBy { it.id }.toMutableMap()
        matches.forEach { result[it.folder.id] = it.folder }
        val paths = mutableSetOf<Pair<String?, String>>()
        for (folder in result.values) {
            require(paths.add(folder.parentId to FolderRules.nameKey(folder.name))) {
                "云端目录移动或改名后与手机的同级目录重名。请在电脑上调整目录并重新保存，手机未覆盖原目录。"
            }
        }
        return matches
    }
}
