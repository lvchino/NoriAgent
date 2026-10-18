// SuperBizAgent 前端应用
class SuperBizAgentApp {
    constructor() {
        this.apiBaseUrl = 'http://localhost:9900/api';
        this.currentMode = 'stream'; // 'quick' 或 'stream'，默认流式
        this.sessionId = this.generateSessionId();
        this.isStreaming = false;
        this.currentChatHistory = []; // 当前对话的消息历史
        this.chatHistories = this.loadChatHistories(); // 所有历史对话
        this.isCurrentChatFromHistory = false; // 标记当前对话是否是从历史记录加载的
        
        this.initializeElements();
        this.bindEvents();
        this.restoreSidebarState();
        this.updateUI();
        this.initMarkdown();
        this.checkAndSetCentered();
        this.renderChatHistory();
    }

    // 初始化Markdown配置
    initMarkdown() {
        // 等待 marked 库加载完成
        const checkMarked = () => {
            if (typeof marked !== 'undefined') {
                try {
                    // 配置marked选项
                    marked.setOptions({
                        breaks: true,  // 支持GFM换行
                        gfm: true,     // 启用GitHub风格的Markdown
                        headerIds: false,
                        mangle: false
                    });

                    // 配置代码高亮
                    if (typeof hljs !== 'undefined') {
                        marked.setOptions({
                            highlight: function(code, lang) {
                                if (lang && hljs.getLanguage(lang)) {
                                    try {
                                        return hljs.highlight(code, { language: lang }).value;
                                    } catch (err) {
                                        console.error('代码高亮失败:', err);
                                    }
                                }
                                return code;
                            }
                        });
                    }
                    console.log('Markdown 渲染库初始化成功');
                } catch (e) {
                    console.error('Markdown 配置失败:', e);
                }
            } else {
                // 如果 marked 还没加载，等待一段时间后重试
                setTimeout(checkMarked, 100);
            }
        };
        checkMarked();
    }

    // 安全地渲染 Markdown
    renderMarkdown(content) {
        if (!content) return '';
        
        // 检查 marked 是否可用
        if (typeof marked === 'undefined') {
            console.warn('marked 库未加载，使用纯文本显示');
            return this.escapeHtml(content);
        }
        
        try {
            const html = marked.parse(content);
            return html;
        } catch (e) {
            console.error('Markdown 渲染失败:', e);
            return this.escapeHtml(content);
        }
    }

    // 高亮代码块
    highlightCodeBlocks(container) {
        if (typeof hljs !== 'undefined' && container) {
            try {
                container.querySelectorAll('pre code').forEach((block) => {
                    if (!block.classList.contains('hljs')) {
                        hljs.highlightElement(block);
                    }
                });
            } catch (e) {
                console.error('代码高亮失败:', e);
            }
        }
    }

    // 初始化DOM元素
    initializeElements() {
        // 侧边栏元素
        this.sidebar = document.querySelector('.sidebar');
        this.appLayout = document.querySelector('.app-layout');
        this.sidebarCollapseBtn = document.getElementById('sidebarCollapseBtn');
        this.sidebarExpandBtn = document.getElementById('sidebarExpandBtn');
        this.newChatBtn = document.getElementById('newChatBtn');
        
        // 输入区域元素
        this.messageInput = document.getElementById('messageInput');
        this.sendButton = document.getElementById('sendButton');
        this.toolsBtn = document.getElementById('toolsBtn');
        this.toolsMenu = document.getElementById('toolsMenu');
        this.uploadFileItem = document.getElementById('uploadFileItem');
        this.modeSelectorBtn = document.getElementById('modeSelectorBtn');
        this.modeDropdown = document.getElementById('modeDropdown');
        this.currentModeText = document.getElementById('currentModeText');
        this.fileInput = document.getElementById('fileInput');
        
        // 聊天区域元素
        this.chatMessages = document.getElementById('chatMessages');
        this.loadingOverlay = document.getElementById('loadingOverlay');
        this.chatContainer = document.querySelector('.chat-container');
        this.welcomeGreeting = document.getElementById('welcomeGreeting');
        this.chatHistoryList = document.getElementById('chatHistoryList');
        
        // 初始化时检查是否需要居中
        this.checkAndSetCentered();
    }

    // 绑定事件监听器
    bindEvents() {
        // 新建对话
        if (this.newChatBtn) {
            this.newChatBtn.addEventListener('click', () => this.newChat());
        }
        
        // 侧边栏折叠/展开
        if (this.sidebarCollapseBtn) {
            this.sidebarCollapseBtn.addEventListener('click', () => this.setSidebarCollapsed(true));
        }
        if (this.sidebarExpandBtn) {
            this.sidebarExpandBtn.addEventListener('click', () => this.setSidebarCollapsed(false));
        }
        
        // 模式选择下拉菜单
        if (this.modeSelectorBtn) {
            this.modeSelectorBtn.addEventListener('click', (e) => {
                e.stopPropagation();
                this.toggleModeDropdown();
            });
        }
        
        // 下拉菜单项点击
        const dropdownItems = document.querySelectorAll('.dropdown-item');
        dropdownItems.forEach(item => {
            item.addEventListener('click', (e) => {
                const mode = item.getAttribute('data-mode');
                this.selectMode(mode);
                this.closeModeDropdown();
            });
        });
        
        // 点击外部关闭下拉菜单
        document.addEventListener('click', (e) => {
            if (!this.modeSelectorBtn.contains(e.target) && 
                !this.modeDropdown.contains(e.target)) {
                this.closeModeDropdown();
            }
        });
        
        // 发送消息
        if (this.sendButton) {
            this.sendButton.addEventListener('click', () => this.sendMessage());
        }
        
        if (this.messageInput) {
            this.messageInput.addEventListener('keypress', (e) => {
                if (e.key === 'Enter' && !e.shiftKey) {
                    e.preventDefault();
                    this.sendMessage();
                }
            });
        }

        // 首页示例只填入输入框，交由用户确认后再发送
        document.querySelectorAll('.example-prompt').forEach((button) => {
            button.addEventListener('click', () => {
                if (!this.messageInput || this.isStreaming) return;
                this.messageInput.value = button.dataset.prompt || '';
                this.messageInput.focus();
                this.messageInput.setSelectionRange(this.messageInput.value.length, this.messageInput.value.length);
            });
        });
        
        // 工具按钮和菜单
        if (this.toolsBtn) {
            this.toolsBtn.addEventListener('click', (e) => {
                e.stopPropagation();
                this.toggleToolsMenu();
            });
        }
        
        // 工具菜单项点击事件
        if (this.uploadFileItem) {
            this.uploadFileItem.addEventListener('click', () => {
                if (this.fileInput) {
                    this.fileInput.click();
                }
                this.closeToolsMenu();
            });
        }
        
        // 点击外部关闭工具菜单
        document.addEventListener('click', (e) => {
            if (this.toolsBtn && this.toolsMenu && 
                !this.toolsBtn.contains(e.target) && 
                !this.toolsMenu.contains(e.target)) {
                this.closeToolsMenu();
            }
        });
        
        if (this.fileInput) {
            this.fileInput.addEventListener('change', (e) => this.handleFileSelect(e));
        }
    }

    // 切换工具菜单显示/隐藏
    toggleToolsMenu() {
        if (this.toolsMenu && this.toolsBtn) {
            const wrapper = this.toolsBtn.closest('.tools-btn-wrapper');
            if (wrapper) {
                wrapper.classList.toggle('active');
            }
        }
    }

    // 关闭工具菜单
    closeToolsMenu() {
        if (this.toolsMenu && this.toolsBtn) {
            const wrapper = this.toolsBtn.closest('.tools-btn-wrapper');
            if (wrapper) {
                wrapper.classList.remove('active');
            }
        }
    }

    // 设置侧边栏折叠状态并持久化
    setSidebarCollapsed(collapsed) {
        if (!this.appLayout) return;
        this.appLayout.classList.toggle('sidebar-collapsed', collapsed);
        try {
            localStorage.setItem('noriagent.sidebar.collapsed', collapsed ? '1' : '0');
        } catch (e) {
            // 忽略隐私模式等场景下的存储异常
        }
    }

    // 恢复侧边栏折叠状态
    restoreSidebarState() {
        let collapsed = false;
        try {
            collapsed = localStorage.getItem('noriagent.sidebar.collapsed') === '1';
        } catch (e) {
            collapsed = false;
        }
        this.setSidebarCollapsed(collapsed);
    }

    // 新建对话
    newChat() {
        if (this.isStreaming) {
            this.showNotification('请等待当前对话完成后再新建对话', 'warning');
            return;
        }
        
        // 如果当前有对话内容，且不是从历史记录加载的，才保存为新的历史对话
        // 如果是从历史记录加载的，只需要更新该历史记录
        if (this.currentChatHistory.length > 0) {
            if (this.isCurrentChatFromHistory) {
                // 当前对话是从历史记录加载的，更新该历史记录
                this.updateCurrentChatHistory();
            } else {
                // 当前对话是新对话，保存为新的历史对话
                this.saveCurrentChat();
            }
        }
        
        // 停止所有进行中的操作
        this.isStreaming = false;
        
        // 清空输入框
        if (this.messageInput) {
            this.messageInput.value = '';
        }
        
        // 清空当前对话历史
        this.currentChatHistory = [];
        
        // 重置标记
        this.isCurrentChatFromHistory = false;
        
        // 清空聊天记录
        if (this.chatMessages) {
            this.chatMessages.innerHTML = '';
        }
        
        // 生成新的会话ID
        this.sessionId = this.generateSessionId();
        
        // 重置模式为默认的流式
        this.currentMode = 'stream';
        this.updateUI();
        
        // 重新设置居中样式（确保对话框居中显示）
        this.checkAndSetCentered();
        
        // 确保容器有过渡动画
        if (this.chatContainer) {
            this.chatContainer.style.transition = 'all 0.5s ease';
        }
        
        // 更新历史对话列表
        this.renderChatHistory();
    }
    
    // 保存当前对话到历史记录（新建）
    saveCurrentChat() {
        if (this.currentChatHistory.length === 0) {
            return;
        }
        
        // 检查是否已存在相同ID的历史记录
        const existingIndex = this.chatHistories.findIndex(h => h.id === this.sessionId);
        if (existingIndex !== -1) {
            // 如果已存在，更新而不是新建
            this.updateCurrentChatHistory();
            return;
        }
        
        // 获取对话标题（使用第一条用户消息的前30个字符）
        const firstUserMessage = this.currentChatHistory.find(msg => msg.type === 'user');
        const title = firstUserMessage ? 
            (firstUserMessage.content.substring(0, 30) + (firstUserMessage.content.length > 30 ? '...' : '')) : 
            '新对话';
        
        const chatHistory = {
            id: this.sessionId,
            title: title,
            messages: [...this.currentChatHistory],
            createdAt: new Date().toISOString(),
            updatedAt: new Date().toISOString()
        };
        
        // 添加到历史记录列表的开头
        this.chatHistories.unshift(chatHistory);
        
        // 限制历史记录数量（最多保存50条）
        if (this.chatHistories.length > 50) {
            this.chatHistories = this.chatHistories.slice(0, 50);
        }
        
        // 保存到localStorage
        this.saveChatHistories();
    }
    
    // 更新当前对话的历史记录
    updateCurrentChatHistory() {
        if (this.currentChatHistory.length === 0) {
            return;
        }
        
        const existingIndex = this.chatHistories.findIndex(h => h.id === this.sessionId);
        if (existingIndex === -1) {
            // 如果不存在，调用保存方法
            this.saveCurrentChat();
            return;
        }
        
        // 更新现有的历史记录
        const history = this.chatHistories[existingIndex];
        history.messages = [...this.currentChatHistory];
        history.updatedAt = new Date().toISOString();
        
        // 如果标题需要更新（第一条消息改变了）
        const firstUserMessage = this.currentChatHistory.find(msg => msg.type === 'user');
        if (firstUserMessage) {
            const newTitle = firstUserMessage.content.substring(0, 30) + (firstUserMessage.content.length > 30 ? '...' : '');
            if (history.title !== newTitle) {
                history.title = newTitle;
            }
        }
        
        // 保存到localStorage
        this.saveChatHistories();
    }
    
    // 加载历史对话列表
    loadChatHistories() {
        try {
            const stored = localStorage.getItem('chatHistories');
            return stored ? JSON.parse(stored) : [];
        } catch (e) {
            console.error('加载历史对话失败:', e);
            return [];
        }
    }
    
    // 保存历史对话列表到localStorage
    saveChatHistories() {
        try {
            localStorage.setItem('chatHistories', JSON.stringify(this.chatHistories));
        } catch (e) {
            console.error('保存历史对话失败:', e);
        }
    }
    
    // 渲染历史对话列表
    renderChatHistory() {
        if (!this.chatHistoryList) {
            return;
        }
        
        this.chatHistoryList.innerHTML = '';
        
        if (this.chatHistories.length === 0) {
            return;
        }
        
        this.chatHistories.forEach((history, index) => {
            const historyItem = document.createElement('div');
            historyItem.className = 'history-item';
            historyItem.dataset.historyId = history.id;
            
            historyItem.innerHTML = `
                <div class="history-item-content">
                    <span class="history-item-title">${this.escapeHtml(history.title)}</span>
                </div>
                <button class="history-item-delete" data-history-id="${history.id}" title="删除">
                    <svg viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg">
                        <path d="M18 6L6 18M6 6L18 18" stroke="currentColor" stroke-width="2" stroke-linecap="round"/>
                    </svg>
                </button>
            `;
            
            // 点击历史项加载对话
            historyItem.addEventListener('click', (e) => {
                if (!e.target.closest('.history-item-delete')) {
                    this.loadChatHistory(history.id);
                }
            });
            
            // 删除历史对话
            const deleteBtn = historyItem.querySelector('.history-item-delete');
            deleteBtn.addEventListener('click', (e) => {
                e.stopPropagation();
                this.deleteChatHistory(history.id);
            });
            
            this.chatHistoryList.appendChild(historyItem);
        });
    }
    
    // 加载历史对话
    loadChatHistory(historyId) {
        const history = this.chatHistories.find(h => h.id === historyId);
        if (!history) {
            return;
        }
        
        // 如果当前有对话内容，且不是同一个对话，先保存
        if (this.currentChatHistory.length > 0 && this.sessionId !== historyId) {
            if (this.isCurrentChatFromHistory) {
                // 如果当前对话也是从历史记录加载的，更新它
                this.updateCurrentChatHistory();
            } else {
                // 如果当前对话是新对话，保存为新历史
                this.saveCurrentChat();
            }
        }
        
        // 加载历史对话
        this.sessionId = history.id;
        this.currentChatHistory = [...history.messages];
        this.isCurrentChatFromHistory = true; // 标记为从历史记录加载
        
        // 清空并重新渲染消息
        if (this.chatMessages) {
            this.chatMessages.innerHTML = '';
            history.messages.forEach(msg => {
                this.addMessage(msg.type, msg.content, false, false); // false表示不是流式，false表示不保存到历史（因为已经存在）
            });
        }
        
        // 更新UI
        this.checkAndSetCentered();
        this.renderChatHistory();
    }
    
    // 删除历史对话
    deleteChatHistory(historyId) {
        this.chatHistories = this.chatHistories.filter(h => h.id !== historyId);
        this.saveChatHistories();
        this.renderChatHistory();
        
        // 如果删除的是当前对话，清空当前对话
        if (this.sessionId === historyId) {
            this.currentChatHistory = [];
            if (this.chatMessages) {
                this.chatMessages.innerHTML = '';
            }
            this.sessionId = this.generateSessionId();
            this.checkAndSetCentered();
        }
    }

    // 切换模式下拉菜单
    toggleModeDropdown() {
        if (this.modeSelectorBtn && this.modeDropdown) {
            const wrapper = this.modeSelectorBtn.closest('.mode-selector-wrapper');
            if (wrapper) {
                wrapper.classList.toggle('active');
            }
        }
    }

    // 关闭模式下拉菜单
    closeModeDropdown() {
        if (this.modeSelectorBtn && this.modeDropdown) {
            const wrapper = this.modeSelectorBtn.closest('.mode-selector-wrapper');
            if (wrapper) {
                wrapper.classList.remove('active');
            }
        }
    }

    // 选择模式
    selectMode(mode) {
        if (this.isStreaming) {
            this.showNotification('请等待当前对话完成后再切换模式', 'warning');
            return;
        }
        
        this.currentMode = mode;
        this.updateUI();
        
        const modeNames = {
            'quick': '快速',
            'stream': '流式'
        };
        
        this.showNotification(`已切换到${modeNames[mode]}模式`, 'info');
    }

    // 更新UI
    updateUI() {
        // 更新模式选择器显示
        if (this.currentModeText) {
            const modeNames = {
                'quick': '快速',
                'stream': '流式'
            };
            this.currentModeText.textContent = modeNames[this.currentMode] || '快速';
        }
        
        // 更新下拉菜单选中状态
        const dropdownItems = document.querySelectorAll('.dropdown-item');
        dropdownItems.forEach(item => {
            const mode = item.getAttribute('data-mode');
            if (mode === this.currentMode) {
                item.classList.add('active');
            } else {
                item.classList.remove('active');
            }
        });
        
        // 更新发送按钮状态
        if (this.sendButton) {
            this.sendButton.disabled = this.isStreaming;
        }
        
        // 更新输入框状态
        if (this.messageInput) {
            this.messageInput.disabled = this.isStreaming;
            this.messageInput.placeholder = '问问 NoriAgent';
        }
    }

    // 生成随机会话ID
    generateSessionId() {
        return 'session_' + Math.random().toString(36).substr(2, 9) + '_' + Date.now();
    }

    // 发送消息
    async sendMessage() {
        let message = '';
        if (this.messageInput) {
            message = this.messageInput.value.trim();
        }
        
        if (!message) {
            this.showNotification('请输入消息内容', 'warning');
            return;
        }

        if (this.isStreaming) {
            this.showNotification('请等待当前对话完成', 'warning');
            return;
        }

        // 显示用户消息
        this.addMessage('user', message);
        
        // 清空输入框
        if (this.messageInput) {
            this.messageInput.value = '';
        }

        // 设置发送状态
        this.isStreaming = true;
        this.updateUI();

        try {
            if (this.currentMode === 'quick') {
                await this.sendQuickMessage(message);
            } else if (this.currentMode === 'stream') {
                await this.sendStreamMessage(message);
            }
        } catch (error) {
            console.error('发送消息失败:', error);
            this.addMessage('assistant', '抱歉，发送消息时出现错误：' + error.message);
        } finally {
            this.isStreaming = false;
            this.updateUI();
            
            // 如果当前对话是从历史记录加载的，更新历史记录
            if (this.isCurrentChatFromHistory && this.currentChatHistory.length > 0) {
                this.updateCurrentChatHistory();
                this.renderChatHistory(); // 更新历史对话列表显示
            }
        }
    }

    // 发送快速消息（普通对话）
    async sendQuickMessage(message) {
        // 添加等待提示消息
        const loadingMessage = this.addLoadingMessage('正在思考...');
        
        try {
            const response = await fetch(`${this.apiBaseUrl}/chat`, {
                method: 'POST',
                headers: {
                    'Content-Type': 'application/json',
                },
                body: JSON.stringify({
                    Id: this.sessionId,
                    Question: message
                })
            });

            if (!response.ok) {
                throw new Error(`HTTP错误: ${response.status}`);
            }

            const data = await response.json();
            console.log('[sendQuickMessage] 响应数据:', JSON.stringify(data));
            
            // 移除等待提示消息
            if (loadingMessage && loadingMessage.parentNode) {
                loadingMessage.parentNode.removeChild(loadingMessage);
            }
            
            // 统一响应格式：检查 data.code 或 data.message 判断请求是否成功
            if (data.code === 200 || data.message === 'success') {
                // data.data 是 ChatResponse 对象
                const chatResponse = data.data;
                
                if (chatResponse && chatResponse.success) {
                    // 成功：添加实际响应消息（即使 answer 为空也显示）
                    const answer = chatResponse.answer || '（无回复内容）';
                    this.addMessage('assistant', answer);
                } else if (chatResponse && chatResponse.errorMessage) {
                    // 业务错误
                    throw new Error(chatResponse.errorMessage);
                } else {
                    // 兜底：尝试显示任何可用内容
                    const fallbackAnswer = chatResponse?.answer || chatResponse?.errorMessage || '服务返回了空内容';
                    this.addMessage('assistant', fallbackAnswer);
                }
            } else {
                // HTTP 成功但业务失败
                throw new Error(data.message || '请求失败');
            }
        } catch (error) {
            // 出错时也要移除等待提示消息
            if (loadingMessage && loadingMessage.parentNode) {
                loadingMessage.parentNode.removeChild(loadingMessage);
            }
            throw error;
        }
    }

    // 发送流式消息
    async sendStreamMessage(message) {
        try {
            const response = await fetch(`${this.apiBaseUrl}/chat_stream`, {
                method: 'POST',
                headers: {
                    'Content-Type': 'application/json',
                },
                body: JSON.stringify({
                    Id: this.sessionId,
                    Question: message
                })
            });

            if (!response.ok) {
                throw new Error(`HTTP错误: ${response.status}`);
            }
            
            // 创建助手消息元素
            const assistantMessageElement = this.addMessage('assistant', '', true);
            let fullResponse = '';

            // 处理流式响应
            const reader = response.body.getReader();
            const decoder = new TextDecoder();
            let buffer = '';
            let currentEvent = '';
            // 只有收到业务层的 done 才算真正完成；连接提前关闭时不能当成完整报告
            let receivedDone = false;

            try {
                while (true) {
                    const { done, value } = await reader.read();
                    
                    if (done) {
                        // reader 流结束：区分「正常完成」与「连接提前中断」
                        if (receivedDone) {
                            this.handleStreamComplete(assistantMessageElement, fullResponse);
                        } else {
                            this.handleStreamInterrupted(assistantMessageElement, fullResponse);
                        }
                        break;
                    }

                    // 解码数据并添加到缓冲区
                    buffer += decoder.decode(value, { stream: true });
                    
                    // 按行分割处理
                    const lines = buffer.split('\n');
                    // 保留最后一行（可能不完整）
                    buffer = lines.pop() || '';
                    
                    for (const line of lines) {
                        if (line.trim() === '') continue;
                        
                        console.log('[SSE调试] 收到行:', line);
                        
                        // 解析SSE格式
                        if (line.startsWith('id:')) {
                            console.log('[SSE调试] 解析到ID');
                            continue;
                        } else if (line.startsWith('event:')) {
                            // 兼容 "event:message" 和 "event: message" 两种格式
                            currentEvent = line.substring(6).trim();
                            console.log('[SSE调试] 解析到事件类型:', currentEvent);
                            // 注意：后端统一使用 "message" 事件名，真正的类型在 data 的 JSON 中
                            continue;
                        } else if (line.startsWith('data:')) {
                            // 兼容 "data:xxx" 和 "data: xxx" 两种格式
                            const rawData = line.substring(5).trim();
                            console.log('[SSE调试] 解析到数据, currentEvent:', currentEvent, ', rawData:', rawData);
                            
                            // 兼容旧格式 [DONE] 标记
                            if (rawData === '[DONE]') {
                                // 流结束标记，将内容转换为Markdown渲染
                                this.handleStreamComplete(assistantMessageElement, fullResponse);
                                return;
                            }
                            
                            // 处理 SSE 数据
                            try {
                                // 尝试解析为 SseMessage 格式的 JSON
                                const sseMessage = JSON.parse(rawData);
                                console.log('[SSE调试] 解析JSON成功:', sseMessage);
                                
                                if (sseMessage && typeof sseMessage.type === 'string') {
                                    if (sseMessage.type === 'content') {
                                        const content = sseMessage.data || '';
                                        const isFirstContent = fullResponse.length === 0;
                                        fullResponse += content;
                                        console.log('[SSE调试] 添加内容:', content);
                                        // 首个正文块到达时把诊断时间线折叠为摘要条，不遮挡报告正文
                                        if (isFirstContent) {
                                            this.collapseTimelineToSummary(assistantMessageElement);
                                        }
                                        
                                        // 实时渲染 Markdown
                                        if (assistantMessageElement) {
                                            const messageContent = assistantMessageElement.querySelector('.message-content');
                                            messageContent.innerHTML = this.renderMarkdown(fullResponse);
                                            // 高亮代码块
                                            this.highlightCodeBlocks(messageContent);
                                            this.scrollToBottom();
                                        }
                                    } else if (sseMessage.type === 'done') {
                                        console.log('[SSE调试] 收到done标记，流结束');
                                        receivedDone = true;
                                        this.handleStreamComplete(assistantMessageElement, fullResponse);
                                        return;
                                    } else if (sseMessage.type === 'progress') {
                                        // 阶段进度：可能是结构化事件 JSON，也可能是纯文本；单独展示，不计入回答正文
                                        this.handleProgressMessage(assistantMessageElement, sseMessage.data || '');
                                    } else if (sseMessage.type === 'heartbeat') {
                                        // 心跳：携带已执行秒数，更新进度区计时器（既保活又消除「卡死感」）
                                        this.renderHeartbeat(assistantMessageElement, sseMessage.data);
                                        continue;
                                    } else if (sseMessage.type === 'experience') {
                                        // 经验草稿：诊断完成后弹出可编辑卡片，由用户确认是否沉淀
                                        try {
                                            const drafts = JSON.parse(sseMessage.data || '[]');
                                            if (Array.isArray(drafts) && drafts.length > 0) {
                                                this.renderExperienceCards(drafts, assistantMessageElement);
                                            }
                                        } catch (expErr) {
                                            console.warn('[SSE调试] 经验草稿解析失败:', expErr.message);
                                        }
                                    } else if (sseMessage.type === 'error') {
                                        console.error('[SSE调试] 收到错误:', sseMessage.data);
                                        this.clearProgressStatus(assistantMessageElement);
                                        if (assistantMessageElement) {
                                            const messageContent = assistantMessageElement.querySelector('.message-content');
                                            messageContent.innerHTML = this.renderMarkdown('错误: ' + (sseMessage.data || '未知错误'));
                                        }
                                        return;
                                    }
                                } else {
                                    // 不是标准 SseMessage 格式，尝试兼容处理
                                    console.log('[SSE调试] 非标准格式，尝试兼容处理');
                                    fullResponse += rawData;
                                    if (assistantMessageElement) {
                                        const messageContent = assistantMessageElement.querySelector('.message-content');
                                        messageContent.innerHTML = this.renderMarkdown(fullResponse);
                                        this.highlightCodeBlocks(messageContent);
                                        this.scrollToBottom();
                                    }
                                }
                            } catch (e) {
                                // JSON 解析失败，尝试兼容旧格式
                                console.log('[SSE调试] JSON解析失败，使用兼容模式:', e.message);
                                if (rawData === '') {
                                    fullResponse += '\n';
                                } else {
                                    fullResponse += rawData;
                                }
                                
                                if (assistantMessageElement) {
                                    const messageContent = assistantMessageElement.querySelector('.message-content');
                                    messageContent.innerHTML = this.renderMarkdown(fullResponse);
                                    this.highlightCodeBlocks(messageContent);
                                    this.scrollToBottom();
                                }
                            }
                        }
                    }
                }
            } finally {
                reader.releaseLock();
            }
        } catch (error) {
            throw error;
        }
    }

    // 添加消息到聊天界面
    addMessage(type, content, isStreaming = false, saveToHistory = true) {
        // 检查是否是第一条消息，如果是则移除居中样式
        const isFirstMessage = this.chatMessages && this.chatMessages.querySelectorAll('.message').length === 0;
        
        // 保存消息到当前对话历史（如果不是流式消息且需要保存）
        if (!isStreaming && saveToHistory && content) {
            this.currentChatHistory.push({
                type: type,
                content: content,
                timestamp: new Date().toISOString()
            });
        }
        
        const messageDiv = document.createElement('div');
        messageDiv.className = `message ${type}${isStreaming ? ' streaming' : ''}`;

        // 如果是assistant消息，添加头像图标
        if (type === 'assistant') {
            const messageAvatar = document.createElement('div');
            messageAvatar.className = 'message-avatar';
            messageAvatar.innerHTML = `
                <svg width="20" height="20" viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg">
                    <path d="M12 2L15.09 8.26L22 9.27L17 14.14L18.18 21.02L12 17.77L5.82 21.02L7 14.14L2 9.27L8.91 8.26L12 2Z" fill="white"/>
                </svg>
            `;
            messageDiv.appendChild(messageAvatar);
        }

        // 创建消息内容包装器
        const messageContentWrapper = document.createElement('div');
        messageContentWrapper.className = 'message-content-wrapper';

        const messageContent = document.createElement('div');
        messageContent.className = 'message-content';
        
        // 如果是assistant消息且不是流式消息，使用Markdown渲染
        if (type === 'assistant' && !isStreaming) {
            messageContent.innerHTML = this.renderMarkdown(content);
            // 高亮代码块
            this.highlightCodeBlocks(messageContent);
        } else {
            // 用户消息或流式消息使用纯文本
            messageContent.textContent = content;
        }

        messageContentWrapper.appendChild(messageContent);
        messageDiv.appendChild(messageContentWrapper);

        if (this.chatMessages) {
            this.chatMessages.appendChild(messageDiv);
            
            // 如果是第一条消息，移除居中样式并添加动画
            if (isFirstMessage && this.chatContainer) {
                this.chatContainer.classList.remove('centered');
                // 添加动画类
                this.chatContainer.style.transition = 'all 0.5s ease';
            }
            
            this.scrollToBottom();
        }

        return messageDiv;
    }

    // 添加带加载动画的消息
    addLoadingMessage(content) {
        const messageDiv = document.createElement('div');
        messageDiv.className = 'message assistant';

        // 添加头像图标
        const messageAvatar = document.createElement('div');
        messageAvatar.className = 'message-avatar';
        messageAvatar.innerHTML = `
            <svg width="20" height="20" viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg">
                <path d="M12 2L15.09 8.26L22 9.27L17 14.14L18.18 21.02L12 17.77L5.82 21.02L7 14.14L2 9.27L8.91 8.26L12 2Z" fill="white"/>
            </svg>
        `;
        messageDiv.appendChild(messageAvatar);

        // 创建消息内容包装器
        const messageContentWrapper = document.createElement('div');
        messageContentWrapper.className = 'message-content-wrapper';

        const messageContent = document.createElement('div');
        messageContent.className = 'message-content loading-message-content';
        
        // 创建文本和动画容器
        const textSpan = document.createElement('span');
        textSpan.textContent = content;
        
        // 创建旋转动画图标
        const loadingIcon = document.createElement('span');
        loadingIcon.className = 'loading-spinner-icon';
        loadingIcon.innerHTML = `
            <svg width="16" height="16" viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg">
                <path d="M12 2C6.48 2 2 6.48 2 12s4.48 10 10 10 10-4.48 10-10S17.52 2 12 2zm0 18c-4.41 0-8-3.59-8-8s3.59-8 8-8 8 3.59 8 8-3.59 8-8 8z" fill="currentColor" opacity="0.2"/>
                <path d="M12 2C6.48 2 2 6.48 2 12s4.48 10 10 10c1.54 0 3-.36 4.28-1l-1.5-2.6C13.64 19.62 12.84 20 12 20c-4.41 0-8-3.59-8-8s3.59-8 8-8c.84 0 1.64.38 2.18 1l1.5-2.6C13 2.36 12.54 2 12 2z" fill="currentColor"/>
            </svg>
        `;
        
        messageContent.appendChild(textSpan);
        messageContent.appendChild(loadingIcon);
        messageContentWrapper.appendChild(messageContent);
        messageDiv.appendChild(messageContentWrapper);

        if (this.chatMessages) {
            this.chatMessages.appendChild(messageDiv);
            
            // 如果是第一条消息，移除居中样式
            const isFirstMessage = this.chatMessages.querySelectorAll('.message').length === 1;
            if (isFirstMessage && this.chatContainer) {
                this.chatContainer.classList.remove('centered');
                this.chatContainer.style.transition = 'all 0.5s ease';
            }
            
            this.scrollToBottom();
        }

        return messageDiv;
    }
    
    // 检查并设置居中样式
    checkAndSetCentered() {
        if (this.chatMessages && this.chatContainer) {
            const hasMessages = this.chatMessages.querySelectorAll('.message').length > 0;
            if (!hasMessages) {
                this.chatContainer.classList.add('centered');
            } else {
                this.chatContainer.classList.remove('centered');
            }
        }
    }

    // 滚动到底部
    scrollToBottom() {
        if (this.chatMessages) {
            this.chatMessages.scrollTop = this.chatMessages.scrollHeight;
        }
    }

    // 处理流式传输完成
    handleStreamComplete(assistantMessageElement, fullResponse) {
        this.collapseTimelineToSummary(assistantMessageElement);
        if (assistantMessageElement) {
            assistantMessageElement.classList.remove('streaming');
            const messageContent = assistantMessageElement.querySelector('.message-content');
            if (messageContent) {
                messageContent.innerHTML = this.renderMarkdown(fullResponse);
                // 高亮代码块
                this.highlightCodeBlocks(messageContent);
            }
        }
        // 保存流式消息到历史记录
        if (fullResponse) {
            this.currentChatHistory.push({
                type: 'assistant',
                content: fullResponse,
                timestamp: new Date().toISOString()
            });
            // 如果当前对话是从历史记录加载的，更新历史记录
            if (this.isCurrentChatFromHistory) {
                this.updateCurrentChatHistory();
                this.renderChatHistory();
            }
        }
    }

    // ==================== 诊断执行时间线（Timeline） ====================

    // 确保时间线容器存在并返回其内部引用（阶段文案 / 计时器 / 步骤列表）
    ensureTimeline(assistantMessageElement) {
        if (!assistantMessageElement) return null;
        const existing = assistantMessageElement.__diagTimeline;
        if (existing && existing.timeline && existing.timeline.isConnected) {
            return existing;
        }
        const wrapper = assistantMessageElement.querySelector('.message-content-wrapper') || assistantMessageElement;
        const timeline = document.createElement('div');
        timeline.className = 'diag-timeline';

        const header = document.createElement('div');
        header.className = 'diag-timeline-header';
        const phase = document.createElement('span');
        phase.className = 'diag-phase';
        phase.textContent = '\u8bca\u65ad\u8fdb\u884c\u4e2d\u2026';
        const timer = document.createElement('span');
        timer.className = 'diag-timer';
        header.appendChild(phase);
        header.appendChild(timer);

        const steps = document.createElement('div');
        steps.className = 'diag-steps';

        timeline.appendChild(header);
        timeline.appendChild(steps);
        wrapper.appendChild(timeline);

        const ref = { timeline, header, phase, timer, steps };
        assistantMessageElement.__diagTimeline = ref;
        assistantMessageElement.__diagStats = { steps: 0, cached: 0, round: 0 };
        return ref;
    }

    // 更新时间线顶部「当前阶段」文案（STAGE 事件，不进 step 列表）
    renderTimelineHeader(assistantMessageElement, text) {
        const ref = this.ensureTimeline(assistantMessageElement);
        if (!ref) return;
        if (text) ref.phase.textContent = text;
        this.scrollToBottom();
    }

    // 追加一个工具调用步骤到时间线（含轮次分组、耗时、缓存命中徽章）
    appendTimelineStep(assistantMessageElement, evt) {
        const ref = this.ensureTimeline(assistantMessageElement);
        if (!ref) return;
        const stats = assistantMessageElement.__diagStats
            || (assistantMessageElement.__diagStats = { steps: 0, cached: 0, round: 0 });

        const round = Number(evt.round) || 0;
        if (round > 0 && round !== stats.round) {
            stats.round = round;
            const label = document.createElement('div');
            label.className = 'diag-round-label';
            label.textContent = round === 1
                ? '\u7b2c 1 \u8f6e\u89c4\u5212'
                : ('\u7b2c ' + round + ' \u8f6e \u00b7 Replan');
            ref.steps.appendChild(label);
        }

        const step = document.createElement('div');
        step.className = 'diag-step';

        const dot = document.createElement('span');
        dot.className = 'diag-step-dot';
        step.appendChild(dot);

        const body = document.createElement('span');
        body.className = 'diag-step-body';

        const nameEl = document.createElement('span');
        nameEl.className = 'diag-step-name';
        nameEl.textContent = this.progressToolLabel(evt.tool) || evt.text || '\u8bca\u65ad\u6b65\u9aa4';
        body.appendChild(nameEl);

        if (evt.target) {
            const targetEl = document.createElement('span');
            targetEl.className = 'diag-step-target';
            targetEl.textContent = evt.target;
            body.appendChild(targetEl);
        }
        if (evt.detail) {
            const detailEl = document.createElement('span');
            detailEl.className = 'diag-step-detail';
            detailEl.textContent = evt.detail;
            body.appendChild(detailEl);
        }

        const ms = Number(evt.elapsedMs);
        if (ms > 0) {
            const timeEl = document.createElement('span');
            timeEl.className = 'diag-step-time';
            timeEl.textContent = (ms / 1000).toFixed(1) + 's';
            body.appendChild(timeEl);
            assistantMessageElement.__diagElapsedSec = Math.round(ms / 1000);
            ref.timer.textContent = '\u5df2\u6267\u884c ' + assistantMessageElement.__diagElapsedSec + 's';
        }

        if (evt.cached === true) {
            const badge = document.createElement('span');
            badge.className = 'diag-badge-cached';
            badge.textContent = '\u7f13\u5b58\u547d\u4e2d';
            body.appendChild(badge);
            stats.cached++;
        }

        step.appendChild(body);
        ref.steps.appendChild(step);
        stats.steps++;
        this.scrollToBottom();
    }

    // 心跳：解析已执行秒数并刷新时间线顶部计时器
    renderHeartbeat(assistantMessageElement, data) {
        if (!assistantMessageElement) return;
        const sec = parseInt(data, 10);
        if (isNaN(sec)) return;
        assistantMessageElement.__diagElapsedSec = sec;
        const ref = assistantMessageElement.__diagTimeline;
        if (ref && ref.timer) {
            ref.timer.textContent = '\u5df2\u6267\u884c ' + sec + 's';
        }
    }

    // 处理 progress 消息：结构化事件走时间线（STAGE→阶段文案，工具→步骤），纯文本回退为一个步骤
    handleProgressMessage(assistantMessageElement, data) {
        const text = String(data == null ? '' : data);
        const trimmed = text.trim();
        let evt = null;
        if (trimmed.startsWith('{')) {
            try {
                evt = JSON.parse(trimmed);
            } catch (e) {
                evt = null;
            }
        }
        if (evt && typeof evt === 'object') {
            if (!evt.tool) {
                this.renderTimelineHeader(assistantMessageElement, evt.text || this.formatProgressEvent(evt));
            } else {
                this.appendTimelineStep(assistantMessageElement, evt);
            }
            return;
        }
        // 纯文本回退（向后兼容）：作为一个步骤追加
        if (trimmed) {
            this.appendTimelineStep(assistantMessageElement, { text: trimmed });
        }
    }

    // 把结构化事件格式化为「工具/目标/说明」的可读文本（供 STAGE 文案回退复用）
    formatProgressEvent(evt) {
        let base = evt.text || this.progressToolLabel(evt.tool) || '\u8bca\u65ad\u8fdb\u884c\u4e2d\u2026';
        if (evt.target && base.indexOf(evt.target) === -1) {
            base += '\uff08' + evt.target + '\uff09';
        }
        if (evt.detail && base.indexOf(evt.detail) === -1) {
            base += ' \u00b7 ' + evt.detail;
        }
        return base;
    }

    // 工具名 → 中文动作标签
    progressToolLabel(tool) {
        if (!tool) return '';
        const map = {
            'queryPrometheusAlerts': '\u67e5\u8be2\u6d3b\u52a8\u544a\u8b66',
            'queryLogs': '\u67e5\u8be2\u65e5\u5fd7',
            'getAvailableLogTopics': '\u83b7\u53d6\u65e5\u5fd7\u4e3b\u9898',
            'queryInternalDocs': '\u68c0\u7d22\u5185\u90e8\u6587\u6863',
            'queryOpsExperience': '\u68c0\u7d22\u5386\u53f2\u7ecf\u9a8c'
        };
        return map[tool] || tool;
    }

    // 报告正文到达或诊断结束时，把时间线折叠为紧凑摘要条（默认折叠，可点击展开回看）
    collapseTimelineToSummary(assistantMessageElement) {
        if (!assistantMessageElement) return;
        const ref = assistantMessageElement.__diagTimeline;
        if (!ref || !ref.timeline || !ref.timeline.isConnected) {
            // 没有时间线（例如纯问答），退回旧的状态行清除逻辑
            this.clearProgressStatus(assistantMessageElement);
            return;
        }
        if (ref.timeline.classList.contains('collapsed')) {
            return;
        }
        const stats = assistantMessageElement.__diagStats || { steps: 0, cached: 0, round: 0 };
        const sec = assistantMessageElement.__diagElapsedSec || 0;

        const summary = document.createElement('div');
        summary.className = 'diag-timeline-summary';
        let summaryText = '\u8bca\u65ad\u5b8c\u6210 \u00b7 ' + stats.steps + ' \u6b65';
        if (stats.cached > 0) {
            summaryText += ' \u00b7 ' + stats.cached + ' \u6b21\u7f13\u5b58\u547d\u4e2d';
        }
        if (sec > 0) {
            summaryText += ' \u00b7 \u7528\u65f6 ' + sec + 's';
        }
        const textSpan = document.createElement('span');
        textSpan.className = 'diag-timeline-summary-text';
        textSpan.textContent = summaryText;

        const toggle = document.createElement('span');
        toggle.className = 'diag-timeline-toggle';
        toggle.textContent = '\u5c55\u5f00';
        toggle.addEventListener('click', () => {
            const collapsed = ref.timeline.classList.toggle('collapsed');
            toggle.textContent = collapsed ? '\u5c55\u5f00' : '\u6536\u8d77';
        });

        summary.appendChild(textSpan);
        summary.appendChild(toggle);

        ref.header.style.display = 'none';
        ref.timeline.insertBefore(summary, ref.timeline.firstChild);
        ref.timeline.classList.add('collapsed');
    }

    // 隐藏阶段进度提示（错误分支使用）：优先隐藏时间线，兼容旧状态行
    clearProgressStatus(assistantMessageElement) {
        if (!assistantMessageElement) return;
        const status = assistantMessageElement.querySelector('.message-status');
        if (status && status.parentNode) {
            status.parentNode.removeChild(status);
        }
        const ref = assistantMessageElement.__diagTimeline;
        if (ref && ref.timeline && ref.timeline.isConnected) {
            ref.timeline.style.display = 'none';
        }
    }

    // 连接提前中断（未收到业务 done）：保留已收到内容，明确标注未完成，不当成完整报告
    handleStreamInterrupted(assistantMessageElement, fullResponse) {
        this.clearProgressStatus(assistantMessageElement);
        if (assistantMessageElement) {
            assistantMessageElement.classList.remove('streaming');
            const messageContent = assistantMessageElement.querySelector('.message-content');
            if (messageContent) {
                const body = fullResponse ? this.renderMarkdown(fullResponse) : '';
                const notice = '<div class="stream-interrupted" style="margin-top:8px;padding:8px 12px;border-left:3px solid #fbbc04;background:#fef7e0;color:#5f6368;font-size:13px;border-radius:4px;">'
                    + '\u26a0\ufe0f \u8fde\u63a5\u5df2\u4e2d\u65ad\uff0c\u8bca\u65ad\u53ef\u80fd\u4ecd\u5728\u540e\u53f0\u6267\u884c\u3002'
                    + (fullResponse ? '\u4ee5\u4e0a\u4e3a\u5df2\u6536\u5230\u7684\u90e8\u5206\u5185\u5bb9\uff0c\u5e76\u975e\u5b8c\u6574\u62a5\u544a\u3002' : '\u672c\u6b21\u672a\u6536\u5230\u4efb\u4f55\u62a5\u544a\u5185\u5bb9\u3002')
                    + '</div>';
                messageContent.innerHTML = body + notice;
                this.highlightCodeBlocks(messageContent);
            }
        }
        // 保留已收到的部分内容到历史（有价值），但标注为中断
        if (fullResponse) {
            this.currentChatHistory.push({
                type: 'assistant',
                content: fullResponse,
                timestamp: new Date().toISOString(),
                interrupted: true
            });
            if (this.isCurrentChatFromHistory) {
                this.updateCurrentChatHistory();
                this.renderChatHistory();
            }
        }
        this.showNotification('\u8fde\u63a5\u5df2\u4e2d\u65ad\uff0c\u8bca\u65ad\u53ef\u80fd\u4ecd\u5728\u540e\u53f0\u6267\u884c', 'warning');
    }

    // ==================== 诊断经验沉淀（前端确认） ====================

    // 经验卡片字段定义：key 对应 OpsExperience 字段，type 决定输入控件
    experienceFields() {
        return [
            { key: 'alertType', label: '\u544a\u8b66\u7c7b\u578b', type: 'input' },
            { key: 'service', label: '\u670d\u52a1', type: 'input' },
            { key: 'symptom', label: '\u75c7\u72b6', type: 'textarea' },
            { key: 'metricsEvidence', label: '\u6307\u6807\u8bc1\u636e', type: 'textarea' },
            { key: 'logEvidence', label: '\u65e5\u5fd7\u8bc1\u636e', type: 'textarea' },
            { key: 'rootCause', label: '\u6839\u56e0', type: 'textarea' },
            { key: 'action', label: '\u5904\u7f6e\u52a8\u4f5c', type: 'textarea' },
            { key: 'outcome', label: '\u5904\u7406\u7ed3\u679c', type: 'textarea' },
            { key: 'applicableCondition', label: '\u9002\u7528\u6761\u4ef6', type: 'textarea' }
        ];
    }

    // 渲染经验沉淀面板：默认折叠为摘要条，展开后逐条手风琴编辑 + 批量沉淀
    renderExperienceCards(drafts, assistantMessageElement) {
        if (!this.chatMessages) return;
        const list = (drafts || []).filter((d) => d && typeof d === 'object');
        if (list.length === 0) return;

        const container = document.createElement('div');
        container.className = 'experience-cards';
        container.appendChild(this.buildExperiencePanel(list));

        if (assistantMessageElement && assistantMessageElement.parentNode) {
            assistantMessageElement.insertAdjacentElement('afterend', container);
        } else {
            this.chatMessages.appendChild(container);
        }
        this.scrollToBottom();
    }

    // 构建统一沉淀面板：折叠头（计数 + 展开/收起） + 逐条候选 + 批量操作
    buildExperiencePanel(drafts) {
        const panel = document.createElement('div');
        panel.className = 'experience-panel collapsed';

        const header = document.createElement('div');
        header.className = 'experience-panel-header';
        const title = document.createElement('span');
        title.className = 'experience-panel-title';
        title.textContent = '💾 沉淀为可复用经验';
        const count = document.createElement('span');
        count.className = 'experience-panel-count';
        count.textContent = drafts.length + ' 条候选';
        const toggle = document.createElement('span');
        toggle.className = 'experience-panel-toggle';
        toggle.textContent = '展开';
        header.appendChild(title);
        header.appendChild(count);
        header.appendChild(toggle);
        header.addEventListener('click', () => {
            const collapsed = panel.classList.toggle('collapsed');
            toggle.textContent = collapsed ? '展开' : '收起';
        });
        panel.appendChild(header);

        const body = document.createElement('div');
        body.className = 'experience-panel-body';
        drafts.forEach((draft, idx) => body.appendChild(this.buildExperienceItem(draft, idx)));

        const panelActions = document.createElement('div');
        panelActions.className = 'experience-panel-actions';
        const saveAllBtn = document.createElement('button');
        saveAllBtn.className = 'experience-btn primary';
        saveAllBtn.textContent = '全部沉淀';
        const discardAllBtn = document.createElement('button');
        discardAllBtn.className = 'experience-btn';
        discardAllBtn.textContent = '全部放弃';
        panelActions.appendChild(saveAllBtn);
        panelActions.appendChild(discardAllBtn);
        body.appendChild(panelActions);
        panel.appendChild(body);

        saveAllBtn.addEventListener('click', () => this.submitAllExperiences(panel));
        discardAllBtn.addEventListener('click', () => this.dismissAllExperiences(panel));

        panel.__expSaveAllBtn = saveAllBtn;
        panel.__expDiscardAllBtn = discardAllBtn;
        return panel;
    }

    // 构建单条候选（手风琴）：摘要行 + 可编辑表单（核心字段 + 更多字段二级折叠）
    buildExperienceItem(draft, index) {
        const CORE_KEYS = ['alertType', 'service', 'symptom', 'rootCause', 'action'];
        const item = document.createElement('div');
        item.className = 'experience-item';

        const summary = document.createElement('div');
        summary.className = 'experience-item-summary';
        const idx = document.createElement('span');
        idx.className = 'experience-item-index';
        idx.textContent = this.circledNumber(index + 1);
        const key = document.createElement('span');
        key.className = 'experience-item-key';
        const alertType = String(draft.alertType || '').trim();
        const service = String(draft.service || '').trim();
        key.textContent = [alertType, service].filter(Boolean).join(' @ ') || '未命名经验';
        const snippet = document.createElement('span');
        snippet.className = 'experience-item-snippet';
        snippet.textContent = this.experienceSnippet(draft);
        const status = document.createElement('span');
        status.className = 'experience-item-status';
        summary.appendChild(idx);
        summary.appendChild(key);
        summary.appendChild(snippet);
        summary.appendChild(status);

        const bodyEl = document.createElement('div');
        bodyEl.className = 'experience-item-body';

        const fields = this.experienceFields();
        fields.filter((f) => CORE_KEYS.indexOf(f.key) !== -1)
            .forEach((f) => bodyEl.appendChild(this.buildExperienceField(f, draft)));

        const moreFields = fields.filter((f) => CORE_KEYS.indexOf(f.key) === -1);
        if (moreFields.length > 0) {
            const moreWrap = document.createElement('div');
            moreWrap.className = 'experience-more collapsed';
            const moreToggle = document.createElement('div');
            moreToggle.className = 'experience-more-toggle';
            moreToggle.textContent = '更多字段（指标/日志/结果/适用条件）';
            const moreBody = document.createElement('div');
            moreBody.className = 'experience-more-body';
            moreFields.forEach((f) => moreBody.appendChild(this.buildExperienceField(f, draft)));
            moreToggle.addEventListener('click', (e) => {
                e.stopPropagation();
                moreWrap.classList.toggle('collapsed');
            });
            moreWrap.appendChild(moreToggle);
            moreWrap.appendChild(moreBody);
            bodyEl.appendChild(moreWrap);
        }

        const actions = document.createElement('div');
        actions.className = 'experience-actions';
        const saveBtn = document.createElement('button');
        saveBtn.className = 'experience-btn primary';
        saveBtn.textContent = '沉淀此条';
        const discardBtn = document.createElement('button');
        discardBtn.className = 'experience-btn';
        discardBtn.textContent = '放弃此条';
        actions.appendChild(saveBtn);
        actions.appendChild(discardBtn);
        bodyEl.appendChild(actions);

        summary.addEventListener('click', () => item.classList.toggle('open'));
        saveBtn.addEventListener('click', (e) => { e.stopPropagation(); this.submitExperienceItem(item); });
        discardBtn.addEventListener('click', (e) => { e.stopPropagation(); this.dismissExperienceItem(item); });

        item.appendChild(summary);
        item.appendChild(bodyEl);
        item.__expSaveBtn = saveBtn;
        item.__expDiscardBtn = discardBtn;
        return item;
    }

    // 构建单个可编辑字段行
    buildExperienceField(f, draft) {
        const row = document.createElement('div');
        row.className = 'experience-field';
        const label = document.createElement('label');
        label.textContent = f.label;
        row.appendChild(label);
        let control;
        if (f.type === 'textarea') {
            control = document.createElement('textarea');
            control.rows = 2;
        } else {
            control = document.createElement('input');
            control.type = 'text';
        }
        control.className = 'experience-input';
        control.setAttribute('data-field', f.key);
        control.value = draft[f.key] == null ? '' : String(draft[f.key]);
        row.appendChild(control);
        return row;
    }

    // 摘要片段：优先症状，其次根因/处置，单行截断
    experienceSnippet(draft) {
        const raw = String(draft.symptom || draft.rootCause || draft.action || '').trim().replace(/\s+/g, ' ');
        if (!raw) return '';
        return raw.length > 40 ? raw.slice(0, 40) + '…' : raw;
    }

    // ①②③… 序号
    circledNumber(n) {
        const chars = ['①', '②', '③', '④', '⑤', '⑥', '⑦', '⑧', '⑨', '⑩'];
        return (n >= 1 && n <= chars.length) ? chars[n - 1] : (n + '.');
    }

    // 提交单条：收集字段 → 校验 → confirm-save → 标记状态；返回是否成功
    async submitExperienceItem(item) {
        if (item.classList.contains('saved')) return true;
        const saveBtn = item.__expSaveBtn;
        const discardBtn = item.__expDiscardBtn;

        const payload = {};
        item.querySelectorAll('[data-field]').forEach((el) => {
            const v = (el.value || '').trim();
            if (v) payload[el.getAttribute('data-field')] = v;
        });

        item.querySelectorAll('.experience-field.invalid').forEach((f) => f.classList.remove('invalid'));

        if (!payload.alertType && !payload.symptom) {
            ['alertType', 'symptom'].forEach((k) => {
                const input = item.querySelector('[data-field="' + k + '"]');
                const field = input && input.closest ? input.closest('.experience-field') : null;
                if (field) field.classList.add('invalid');
            });
            item.classList.add('open');
            const firstInvalid = item.querySelector('.experience-field.invalid .experience-input');
            if (firstInvalid) firstInvalid.focus();
            this.showNotification('至少填写「告警类型」或「症状」后再沉淀', 'warning');
            return false;
        }

        if (saveBtn) { saveBtn.disabled = true; saveBtn.textContent = '沉淀中…'; }
        if (discardBtn) discardBtn.disabled = true;
        try {
            const response = await fetch(`${this.apiBaseUrl}/experience/confirm-save`, {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify(payload)
            });
            const resp = await response.json();
            if (resp && resp.code === 200) {
                this.markItemSaved(item, !!(resp.data && resp.data.merged));
                return true;
            }
            throw new Error((resp && resp.message) || '未知错误');
        } catch (e) {
            console.error('经验沉淀失败:', e);
            this.showNotification('沉淀失败: ' + (e.message || e), 'error');
            if (saveBtn) { saveBtn.disabled = false; saveBtn.textContent = '沉淀此条'; }
            if (discardBtn) discardBtn.disabled = false;
            return false;
        }
    }

    // 批量沉淀：顺序提交所有未处理候选，逐条回显状态
    async submitAllExperiences(panel) {
        const items = Array.prototype.slice.call(panel.querySelectorAll('.experience-item'))
            .filter((it) => !it.classList.contains('saved'));
        if (items.length === 0) {
            this.showNotification('没有待沉淀的候选经验', 'info');
            return;
        }
        const saveAllBtn = panel.__expSaveAllBtn;
        const discardAllBtn = panel.__expDiscardAllBtn;
        if (saveAllBtn) { saveAllBtn.disabled = true; saveAllBtn.textContent = '沉淀中…'; }
        if (discardAllBtn) discardAllBtn.disabled = true;
        let ok = 0;
        for (const it of items) {
            const done = await this.submitExperienceItem(it);
            if (done) ok++;
        }
        this.refreshPanelState(panel);
        this.showNotification('已沉淀 ' + ok + '/' + items.length + ' 条经验', ok === items.length ? 'success' : 'warning');
    }

    // 标记单条已沉淀：状态徽章 + 禁用编辑 + 折叠
    markItemSaved(item, merged) {
        item.classList.add('saved');
        item.classList.remove('open');
        const status = item.querySelector('.experience-item-status');
        if (status) {
            status.textContent = merged ? '🔀 已合并' : '✅ 已沉淀';
            status.classList.add(merged ? 'merged' : 'added');
        }
        item.querySelectorAll('.experience-input').forEach((el) => { el.disabled = true; });
        if (item.__expSaveBtn) { item.__expSaveBtn.disabled = true; item.__expSaveBtn.textContent = merged ? '已合并' : '已沉淀'; }
        if (item.__expDiscardBtn) item.__expDiscardBtn.disabled = true;
    }

    // 放弃单条：移除并刷新面板
    dismissExperienceItem(item) {
        const panel = item.closest ? item.closest('.experience-panel') : null;
        if (item.parentNode) item.parentNode.removeChild(item);
        if (panel) this.refreshPanelState(panel);
    }

    // 全部放弃：移除整个面板
    dismissAllExperiences(panel) {
        if (panel && panel.parentNode) panel.parentNode.removeChild(panel);
    }

    // 刷新面板计数与收尾状态
    refreshPanelState(panel) {
        const all = Array.prototype.slice.call(panel.querySelectorAll('.experience-item'));
        const remaining = all.filter((it) => !it.classList.contains('saved'));
        const savedCount = all.length - remaining.length;
        const count = panel.querySelector('.experience-panel-count');
        const toggle = panel.querySelector('.experience-panel-toggle');
        if (remaining.length === 0) {
            if (count) count.textContent = '已沉淀 ' + savedCount + ' 条';
            if (panel.__expSaveAllBtn) panel.__expSaveAllBtn.disabled = true;
            if (panel.__expDiscardAllBtn) panel.__expDiscardAllBtn.disabled = true;
            panel.classList.add('collapsed');
            if (toggle) toggle.textContent = '展开';
        } else if (count) {
            count.textContent = remaining.length + ' 条待处理';
        }
    }

    // 显示通知
    showNotification(message, type = 'info') {
        // 创建通知元素
        const notification = document.createElement('div');
        notification.className = `notification ${type}`;
        notification.textContent = message;
        notification.style.cssText = `
            position: fixed;
            top: 20px;
            right: 20px;
            padding: 15px 20px;
            border-radius: 8px;
            color: white;
            font-weight: 500;
            z-index: 10000;
            animation: slideIn 0.3s ease;
            max-width: 300px;
        `;

        // 根据类型设置颜色（Google Material Design配色）
        const colors = {
            info: '#1a73e8',
            success: '#34a853',
            warning: '#fbbc04',
            error: '#ea4335'
        };
        notification.style.backgroundColor = colors[type] || colors.info;

        // 添加到页面
        document.body.appendChild(notification);

        // 3秒后自动移除
        setTimeout(() => {
            notification.style.animation = 'slideOut 0.3s ease';
            setTimeout(() => {
                if (notification.parentNode) {
                    notification.parentNode.removeChild(notification);
                }
            }, 300);
        }, 3000);
    }

    // 处理文件选择
    handleFileSelect(event) {
        const file = event.target.files[0];
        if (file) {
            // 验证文件格式
            if (!this.validateFileType(file)) {
                this.showNotification('只支持上传 TXT 或 Markdown (.md) 格式的文件', 'error');
                this.fileInput.value = '';
                return;
            }
            this.uploadFile(file);
        }
    }

    // 验证文件类型
    validateFileType(file) {
        const fileName = file.name.toLowerCase();
        const allowedExtensions = ['.txt', '.md', '.markdown'];
        return allowedExtensions.some(ext => fileName.endsWith(ext));
    }

    // 上传文件到知识库
    async uploadFile(file) {
        // 再次验证文件类型（双重保险）
        if (!this.validateFileType(file)) {
            this.showNotification('只支持上传 TXT 或 Markdown (.md) 格式的文件', 'error');
            return;
        }

        // 验证文件大小（限制为50MB）
        const maxSize = 50 * 1024 * 1024;
        if (file.size > maxSize) {
            this.showNotification('文件大小不能超过50MB', 'error');
            return;
        }

        // 锁定前端并显示上传遮罩层
        this.isStreaming = true;
        this.updateUI();
        this.showUploadOverlay(true, file.name);

        try {
            // 创建 FormData
            const formData = new FormData();
            formData.append('file', file);

            // 发送上传请求
            const response = await fetch(`${this.apiBaseUrl}/upload`, {
                method: 'POST',
                body: formData
            });

            if (!response.ok) {
                throw new Error(`HTTP错误: ${response.status}`);
            }

            const data = await response.json();

            if ((data.code === 200 || data.message === 'success') && data.data) {
                // 上传属于知识库操作而非对话，用右上角轻提示反馈即可，
                // 不写入聊天消息，避免移除 centered 导致欢迎页被切换到对话视图（看起来像跳页）
                this.showNotification(`${file.name} 已成功上传到知识库`, 'success');
            } else {
                throw new Error(data.message || '上传失败');
            }
        } catch (error) {
            console.error('文件上传失败:', error);
            this.showNotification('文件上传失败: ' + error.message, 'error');
        } finally {
            // 清空文件输入
            if (this.fileInput) {
                this.fileInput.value = '';
            }
            // 解锁前端
            this.isStreaming = false;
            this.showUploadOverlay(false);
            this.updateUI();
        }
    }

    // 格式化文件大小
    formatFileSize(bytes) {
        if (bytes === 0) return '0 Bytes';
        const k = 1024;
        const sizes = ['Bytes', 'KB', 'MB', 'GB'];
        const i = Math.floor(Math.log(bytes) / Math.log(k));
        return Math.round(bytes / Math.pow(k, i) * 100) / 100 + ' ' + sizes[i];
    }

    // 发送智能运维请求（SSE 流式模式）
    async sendAIOpsRequest(loadingMessageElement) {
        try {
            const response = await fetch(`${this.apiBaseUrl}/ai_ops`, {
                method: 'POST',
                headers: {
                    'Content-Type': 'application/json',
                }
            });

            if (!response.ok) {
                throw new Error(`HTTP错误: ${response.status}`);
            }

            let fullResponse = '';

            // 处理 SSE 流式响应
            const reader = response.body.getReader();
            const decoder = new TextDecoder();
            let buffer = '';
            let currentEvent = 'message'; // 默认事件类型为 message

            try {
                while (true) {
                    const { done, value } = await reader.read();
                    
                    if (done) {
                        // 流结束，更新最终内容
                        if (fullResponse) {
                            console.log('AI Ops 流结束，更新最终内容，长度:', fullResponse.length);
                            this.updateAIOpsMessage(loadingMessageElement, fullResponse, []);
                        }
                        break;
                    }

                    // 解码数据并添加到缓冲区
                    buffer += decoder.decode(value, { stream: true });
                    
                    // 按行分割处理
                    const lines = buffer.split('\n');
                    // 保留最后一行（可能不完整）
                    buffer = lines.pop() || '';
                    
                    for (const line of lines) {
                        if (line.trim() === '') continue;
                        
                        console.log('[AI Ops SSE] 收到行:', line);
                        
                        // 解析 SSE 格式
                        if (line.startsWith('id:')) {
                            continue;
                        } else if (line.startsWith('event:')) {
                            currentEvent = line.substring(6).trim();
                            console.log('[AI Ops SSE] 事件类型:', currentEvent);
                            continue;
                        } else if (line.startsWith('data:')) {
                            const rawData = line.substring(5).trim();
                            console.log('[AI Ops SSE] 数据:', rawData, ', currentEvent:', currentEvent);
                            
                            // 解析可能包含多个JSON对象的数据
                            const processJsonMessages = (data) => {
                                const jsonPattern = /\{"type"\s*:\s*"[^"]+"\s*,\s*"data"\s*:\s*(?:"[^"]*"|null)\}/g;
                                const matches = data.match(jsonPattern);
                                
                                if (matches && matches.length > 0) {
                                    console.log('[AI Ops SSE] 匹配到', matches.length, '个JSON对象');
                                    for (const jsonStr of matches) {
                                        try {
                                            const sseMessage = JSON.parse(jsonStr);
                                            if (sseMessage.type === 'content') {
                                                fullResponse += sseMessage.data || '';
                                            } else if (sseMessage.type === 'done') {
                                                console.log('AI Ops 流完成，最终内容长度:', fullResponse.length);
                                                this.updateAIOpsMessage(loadingMessageElement, fullResponse, []);
                                                return true;
                                            } else if (sseMessage.type === 'error') {
                                                throw new Error(sseMessage.data || '智能运维分析失败');
                                            }
                                        } catch (e) {
                                            if (e.message.includes('智能运维')) throw e;
                                            console.log('[AI Ops SSE] 单个JSON解析失败:', jsonStr);
                                        }
                                    }
                                    if (loadingMessageElement) {
                                        this.updateAIOpsStreamContent(loadingMessageElement, fullResponse);
                                    }
                                    return false;
                                }
                                return null;
                            };
                            
                            const result = processJsonMessages(rawData);
                            if (result === true) {
                                return; // 流结束
                            } else if (result === null) {
                                // 没有匹配到多个JSON，尝试单个JSON解析
                                try {
                                    const sseMessage = JSON.parse(rawData);
                                    if (sseMessage && sseMessage.type) {
                                        if (sseMessage.type === 'content') {
                                            fullResponse += sseMessage.data || '';
                                            if (loadingMessageElement) {
                                                this.updateAIOpsStreamContent(loadingMessageElement, fullResponse);
                                            }
                                        } else if (sseMessage.type === 'done') {
                                            console.log('AI Ops 流完成，最终内容长度:', fullResponse.length);
                                            this.updateAIOpsMessage(loadingMessageElement, fullResponse, []);
                                            return;
                                        } else if (sseMessage.type === 'error') {
                                            throw new Error(sseMessage.data || '智能运维分析失败');
                                        }
                                    } else {
                                        fullResponse += rawData;
                                        if (loadingMessageElement) {
                                            this.updateAIOpsStreamContent(loadingMessageElement, fullResponse);
                                        }
                                    }
                                } catch (e) {
                                    if (e.message.includes('智能运维')) throw e;
                                    // 非 JSON 格式，直接追加原始数据
                                    fullResponse += rawData;
                                    if (loadingMessageElement) {
                                        this.updateAIOpsStreamContent(loadingMessageElement, fullResponse);
                                    }
                                }
                            }
                        }
                    }
                }
            } finally {
                reader.releaseLock();
            }
        } catch (error) {
            throw error;
        }
    }

    // 更新智能运维流式内容（实时显示）
    updateAIOpsStreamContent(messageElement, content) {
        if (!messageElement) return;
        
        // 添加 aiops-message 类
        messageElement.classList.add('aiops-message');
        
        const messageContentWrapper = messageElement.querySelector('.message-content-wrapper');
        if (messageContentWrapper) {
            let messageContent = messageContentWrapper.querySelector('.message-content');
            if (!messageContent) {
                messageContent = document.createElement('div');
                messageContent.className = 'message-content';
                messageContentWrapper.appendChild(messageContent);
            }
            // 流式显示时使用纯文本
            messageContent.textContent = content;
            this.scrollToBottom();
        }
    }

    // 更新智能运维消息（带折叠详情）
    updateAIOpsMessage(messageElement, response, details) {
        console.log('updateAIOpsMessage 被调用');
        console.log('messageElement:', messageElement);
        console.log('response:', response);
        console.log('response length:', response ? response.length : 0);
        console.log('details:', details);
        
        if (!messageElement) {
            // 如果没有传入消息元素，则创建新消息
            console.log('messageElement 为空，创建新消息');
            return this.addAIOpsMessage(response, details);
        }

        // 添加aiops-message类
        messageElement.classList.add('aiops-message');

        // 获取消息内容包装器
        const messageContentWrapper = messageElement.querySelector('.message-content-wrapper');
        if (!messageContentWrapper) {
            console.error('未找到 message-content-wrapper');
            return;
        }

        // 清空现有内容（保留消息内容容器）
        const messageContent = messageContentWrapper.querySelector('.message-content');
        if (!messageContent) {
            console.error('未找到 message-content');
            return;
        }

        // 移除加载动画相关的类和内容
        messageContent.classList.remove('loading-message-content');
        messageContent.textContent = '';
        
        // 移除加载图标（如果存在）
        const loadingIcon = messageContent.querySelector('.loading-spinner-icon');
        if (loadingIcon) {
            loadingIcon.remove();
        }

        // 详情部分（可折叠）- 先显示
        if (details && details.length > 0) {
            // 检查是否已存在详情容器
            let detailsContainer = messageElement.querySelector('.aiops-details');
            if (!detailsContainer) {
                detailsContainer = document.createElement('div');
                detailsContainer.className = 'aiops-details';
                messageContentWrapper.insertBefore(detailsContainer, messageContent);
            } else {
                // 清空现有详情
                detailsContainer.innerHTML = '';
            }

            const detailsToggle = document.createElement('div');
            detailsToggle.className = 'details-toggle';
            detailsToggle.innerHTML = `
                <svg class="toggle-icon" viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg">
                    <path d="M9 18L15 12L9 6" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"/>
                </svg>
                <span>查看详细步骤 (${details.length}条)</span>
            `;

            const detailsContent = document.createElement('div');
            detailsContent.className = 'details-content';
            
            details.forEach((detail, index) => {
                const detailItem = document.createElement('div');
                detailItem.className = 'detail-item';
                detailItem.innerHTML = `<strong>步骤 ${index + 1}:</strong> ${this.escapeHtml(detail)}`;
                detailsContent.appendChild(detailItem);
            });

            // 点击切换折叠状态
            detailsToggle.addEventListener('click', () => {
                detailsContent.classList.toggle('expanded');
                detailsToggle.classList.toggle('expanded');
            });

            detailsContainer.appendChild(detailsToggle);
            detailsContainer.appendChild(detailsContent);
        }

        // 更新主要响应内容（使用Markdown渲染）
        console.log('开始渲染 Markdown');
        const renderedHtml = this.renderMarkdown(response);
        console.log('Markdown 渲染完成，HTML 长度:', renderedHtml ? renderedHtml.length : 0);
        messageContent.innerHTML = renderedHtml;
        console.log('innerHTML 已设置');
        // 高亮代码块
        this.highlightCodeBlocks(messageContent);
        console.log('代码块高亮完成');
        
        // 保存到历史记录
        this.currentChatHistory.push({
            type: 'assistant',
            content: response,
            timestamp: new Date().toISOString()
        });
        
        this.scrollToBottom();
        return messageElement;
    }

    // 添加智能运维消息（带折叠详情）- 保留用于兼容性
    addAIOpsMessage(response, details) {
        const messageDiv = document.createElement('div');
        messageDiv.className = 'message assistant aiops-message';

        // 添加头像图标
        const messageAvatar = document.createElement('div');
        messageAvatar.className = 'message-avatar';
        messageAvatar.innerHTML = `
            <svg width="20" height="20" viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg">
                <path d="M12 2L15.09 8.26L22 9.27L17 14.14L18.18 21.02L12 17.77L5.82 21.02L7 14.14L2 9.27L8.91 8.26L12 2Z" fill="white"/>
            </svg>
        `;
        messageDiv.appendChild(messageAvatar);

        // 创建消息内容包装器
        const messageContentWrapper = document.createElement('div');
        messageContentWrapper.className = 'message-content-wrapper';

        // 详情部分（可折叠）- 先显示
        if (details && details.length > 0) {
            const detailsContainer = document.createElement('div');
            detailsContainer.className = 'aiops-details';

            const detailsToggle = document.createElement('div');
            detailsToggle.className = 'details-toggle';
            detailsToggle.innerHTML = `
                <svg class="toggle-icon" viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg">
                    <path d="M9 18L15 12L9 6" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"/>
                </svg>
                <span>查看详细步骤 (${details.length}条)</span>
            `;

            const detailsContent = document.createElement('div');
            detailsContent.className = 'details-content';
            
            details.forEach((detail, index) => {
                const detailItem = document.createElement('div');
                detailItem.className = 'detail-item';
                detailItem.innerHTML = `<strong>步骤 ${index + 1}:</strong> ${this.escapeHtml(detail)}`;
                detailsContent.appendChild(detailItem);
            });

            // 点击切换折叠状态
            detailsToggle.addEventListener('click', () => {
                detailsContent.classList.toggle('expanded');
                detailsToggle.classList.toggle('expanded');
            });

            detailsContainer.appendChild(detailsToggle);
            detailsContainer.appendChild(detailsContent);
            messageContentWrapper.appendChild(detailsContainer);
        }

        // 主要响应内容 - 后显示（使用Markdown渲染）
        const messageContent = document.createElement('div');
        messageContent.className = 'message-content';
        messageContent.innerHTML = this.renderMarkdown(response);
        // 高亮代码块
        this.highlightCodeBlocks(messageContent);
        messageContentWrapper.appendChild(messageContent);
        messageDiv.appendChild(messageContentWrapper);
        
        if (this.chatMessages) {
            this.chatMessages.appendChild(messageDiv);
            this.scrollToBottom();
        }

        return messageDiv;
    }

    // HTML转义
    escapeHtml(text) {
        const div = document.createElement('div');
        div.textContent = text;
        return div.innerHTML;
    }

    // 触发智能运维（点击智能运维按钮时直接调用）
    async triggerAIOps() {
        if (this.isStreaming) {
            this.showNotification('请等待当前操作完成', 'warning');
            return;
        }

        // 新建对话
        this.newChat();
        
        // 添加"分析中..."的消息（带旋转动画）
        const loadingMessage = this.addLoadingMessage('分析中...');
        this.currentAIOpsMessage = loadingMessage; // 保存消息引用用于后续更新
        
        // 设置发送状态
        this.isStreaming = true;
        this.updateUI();

        try {
            await this.sendAIOpsRequest(loadingMessage);
        } catch (error) {
            console.error('智能运维分析失败:', error);
            // 更新消息为错误信息
            if (loadingMessage) {
                const messageContent = loadingMessage.querySelector('.message-content');
                if (messageContent) {
                    messageContent.textContent = '抱歉，智能运维分析时出现错误：' + error.message;
                }
            }
        } finally {
            this.isStreaming = false;
            this.currentAIOpsMessage = null;
            this.updateUI();
        }
    }

    // 显示/隐藏加载遮罩层
    showLoadingOverlay(show) {
        if (this.loadingOverlay) {
            if (show) {
                this.loadingOverlay.style.display = 'flex';
                // 更新文字为智能运维
                const loadingText = this.loadingOverlay.querySelector('.loading-text');
                const loadingSubtext = this.loadingOverlay.querySelector('.loading-subtext');
                if (loadingText) loadingText.textContent = '智能运维分析中，请稍候...';
                if (loadingSubtext) loadingSubtext.textContent = '后端正在处理，请耐心等待';
                // 防止页面滚动
                document.body.style.overflow = 'hidden';
            } else {
                this.loadingOverlay.style.display = 'none';
                // 恢复页面滚动
                document.body.style.overflow = '';
            }
        }
    }

    // 显示/隐藏上传遮罩层
    showUploadOverlay(show, fileName = '') {
        if (this.loadingOverlay) {
            if (show) {
                this.loadingOverlay.style.display = 'flex';
                // 更新文字为上传中
                const loadingText = this.loadingOverlay.querySelector('.loading-text');
                const loadingSubtext = this.loadingOverlay.querySelector('.loading-subtext');
                if (loadingText) loadingText.textContent = '正在上传文件...';
                if (loadingSubtext) loadingSubtext.textContent = fileName ? `上传: ${fileName}` : '请稍候';
                // 防止页面滚动
                document.body.style.overflow = 'hidden';
            } else {
                this.loadingOverlay.style.display = 'none';
                // 恢复页面滚动
                document.body.style.overflow = '';
            }
        }
    }
}

// 添加CSS动画
const style = document.createElement('style');
style.textContent = `
    @keyframes slideIn {
        from {
            transform: translateX(100%);
            opacity: 0;
        }
        to {
            transform: translateX(0);
            opacity: 1;
        }
    }
    
    @keyframes slideOut {
        from {
            transform: translateX(0);
            opacity: 1;
        }
        to {
            transform: translateX(100%);
            opacity: 0;
        }
    }
`;
document.head.appendChild(style);

// 初始化应用
document.addEventListener('DOMContentLoaded', () => {
    new SuperBizAgentApp();
});
