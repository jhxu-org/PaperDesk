'use strict';
// Keep the DOM under Android's selection handles stable while a response is streaming.
let pendingUpdate = null;
document.addEventListener('selectionchange', () => {
    if (pendingUpdate && window.getSelection().isCollapsed) window.updateMessages(pendingUpdate);
});
window.updateMessages = payload => {
    if (!window.getSelection().isCollapsed) {
        pendingUpdate = payload;
        return;
    }
    pendingUpdate = null;
    const nearBottom = window.innerHeight + window.scrollY >= document.body.scrollHeight - 120;
    document.documentElement.classList.toggle('dark', payload.dark);
    document.body.classList.toggle('compact', !!payload.compact);
    const container = document.getElementById('messages');
    container.replaceChildren();
    if (!payload.messages.length) {
        const empty = document.createElement('p'); empty.className = 'empty';
        empty.textContent = '读懂一篇论文，从一个问题开始。你可以问研究贡献、方法细节，或长按原文选择一段文字讨论。'; container.append(empty);
    }
    for (const message of payload.messages) {
        const section = document.createElement('section'); section.className = message.role;
        const header = document.createElement('header'); header.textContent = message.role === 'user' ? '你' : 'PaperDesk · 阅读助手';
        const body = document.createElement('div'); body.className = 'body';
        if (message.role === 'user') { body.textContent = message.text; body.style.whiteSpace = 'pre-wrap'; }
        else body.innerHTML = PaperDeskMarkup.render(message.text, message.sources);
        if (!payload.compact) {
            if (message.text.trim()) {
                const select = document.createElement('a');
                select.className = 'select-text';
                select.href = 'paperdesk://select/' + encodeURIComponent(message.id);
                select.textContent = '选取文字';
                header.append(select);
            }
            section.append(header);
        }
        section.append(body);
        if (!payload.compact && message.sources.length) {
            const sources = document.createElement('div'); sources.className = 'sources';
            for (const source of message.sources) {
                const link = document.createElement('a'); link.href = 'paperdesk://source/' + source.id;
                link.textContent = '第 ' + (source.page + 1) + ' 页'; sources.append(link);
            }
            section.append(sources);
        }
        if (!payload.compact && message.status !== 'complete') {
            const status = document.createElement('p'); status.className = 'status';
            status.textContent = {streaming:'正在生成…', cancelled:'已停止生成', failed:'生成中断，可重新提问'}[message.status] || '';
            section.append(status);
        }
        container.append(section);
    }
    if (nearBottom && !payload.compact) window.scrollTo(0, document.body.scrollHeight);
};
