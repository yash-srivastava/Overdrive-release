/**
 * BYD Champ - Performance Monitor Module
 * SOTA real-time performance visualization with smooth canvas charts
 * Features: Interactive crosshair tooltips, smooth animations, value tracking
 * 
 * ON-DEMAND ARCHITECTURE:
 * - Connects only while the visible System or Live subview needs live metrics
 * - Samples Android top only while the visible System subview owns the panel
 * - Loads Battery and Data reports only for their visible subview
 * - Stops timers, heartbeats and backend clients on tab or page hide
 * - Backend only polls CPU/GPU/Memory when clients are connected
 */

window.BYD = window.BYD || {};

BYD.performance = {
    // Configuration
    HISTORY_SIZE: 60,
    UPDATE_INTERVAL: 1000,
    SOC_UPDATE_INTERVAL: 60000, // SOC updates every minute
    HEARTBEAT_INTERVAL: 5000,   // Heartbeat every 5 seconds
    TOP_UPDATE_INTERVAL: 2500,  // One bounded top snapshot every 2.5 seconds
    
    // State
    pollInterval: null,
    socPollInterval: null,
    heartbeatInterval: null,
    clientId: null,              // Assigned by server on connect
    isConnected: false,
    _activeTab: null,
    _lifecycleGeneration: 0,
    _connectAttempt: 0,
    _lifecycleHandlersSetup: false,
    _sohFixPending: false,
    topPollInterval: null,
    _topRequestGeneration: 0,
    _topRequestInFlight: false,
    charts: {},
    history: {
        cpuSystem: [],
        cpuApp: [],
        memSystem: [],
        memApp: [],
        gpu: []
    },
    
    // SOC State
    socTimeRange: 72, // Default 3 days (72 hours)
    _socRequestGeneration: 0,
    socData: {
        history: [],
        stats: {},
        sessions: []
    },

    // Data-usage state
    dataUsageRange: 30, // days
    _dataUsageRequestGeneration: 0,
    dataUsageData: { days: [], enabled: false, available: true },
    
    // Interactive tooltip state
    tooltip: {
        visible: false,
        x: 0,
        y: 0,
        chartId: null,
        dataIndex: -1
    },
    
    // Colors — line/series accents stay constant; surface-dependent fields
    // (grid, text, crosshair, tooltip) get refreshed from CSS tokens by
    // _refreshPalette() so they flip with [data-theme="light"].
    colors: {
        system: '#00D4AA',
        app: '#0EA5E9',
        gpu: '#a855f7',
        soc: '#22c55e',
        charging: '#0EA5E9',
        grid: 'rgba(255, 255, 255, 0.06)',
        text: 'rgba(255, 255, 255, 0.4)',
        textStrong: '#FFFFFF',
        crosshair: 'rgba(255, 255, 255, 0.3)',
        tooltipBg: 'rgba(20, 20, 30, 0.95)',
        tooltipBorder: 'rgba(255, 255, 255, 0.1)',
        tooltipText: '#FFFFFF'
    },

    /**
     * Pull the theme-dependent chart colors out of CSS custom properties so
     * canvas labels react to light/dark mode (data-theme on <html>). Called
     * at init and whenever the theme attribute mutates.
     */
    _refreshPalette() {
        try {
            const s = getComputedStyle(document.documentElement);
            const pick = (name, fallback) => {
                const v = (s.getPropertyValue(name) || '').trim();
                return v || fallback;
            };
            this.colors.grid = pick('--chart-grid', this.colors.grid);
            this.colors.text = pick('--chart-text', this.colors.text);
            this.colors.textStrong = pick('--chart-text-strong', this.colors.textStrong);
            this.colors.crosshair = pick('--chart-crosshair', this.colors.crosshair);
            this.colors.tooltipBg = pick('--chart-tooltip-bg', this.colors.tooltipBg);
            this.colors.tooltipBorder = pick('--chart-tooltip-border', this.colors.tooltipBorder);
            this.colors.tooltipText = pick('--chart-tooltip-text', this.colors.tooltipText);
        } catch (e) { /* keep dark defaults */ }
    },

    _setupThemeObserver() {
        if (this._themeObserver) return;
        const self = this;
        this._themeObserver = new MutationObserver(() => {
            self._refreshPalette();
            try { self.renderAllCharts(); } catch (_) {}
            try { self.renderSocChart(); } catch (_) {}
            try { self.renderVoltageChart(); } catch (_) {}
            try { self.renderThermalChart(); } catch (_) {}
            try { self.renderDataUsageChart(); } catch (_) {}
        });
        this._themeObserver.observe(document.documentElement, {
            attributes: true,
            attributeFilter: ['data-theme']
        });
    },
    
    async init() {
        console.log('[Performance] Initializing...');

        // Initialize history arrays
        for (let i = 0; i < this.HISTORY_SIZE; i++) {
            this.history.cpuSystem.push(0);
            this.history.cpuApp.push(0);
            this.history.memSystem.push(0);
            this.history.memApp.push(0);
            this.history.gpu.push(0);
        }

        // Resolve theme-dependent canvas colors before first paint, then
        // watch for live theme flips from the Android shell.
        this._refreshPalette();
        this._setupThemeObserver();

        // Initialize charts
        this.initCharts();

        // Paint the default state before the first on-demand Data request.
        try { this.applyDataUsageState(); } catch (e) {}

        this.setupLifecycleHandlers();

        // A notification may open this page with another saved subview.
        // Select Battery before loading its reports, and scroll only once SOH
        // has arrived. Hash changes also cover an already-open page.
        var self = this;
        if (BYD.i18n && typeof BYD.i18n.onChange === 'function') {
            BYD.i18n.onChange(function() {
                if (self._shouldRunBatteryReports()) self.fetchSohStatus();
            });
        }
        window.addEventListener('hashchange', function () {
            self._openSohFix();
            self._openBatt12vDeepLink();
        });
        this._openSohFix();
        this._openBatt12vDeepLink();
        this.syncViewLifecycle();

        window.addEventListener('resize', () => this.resizeCharts());

        // app-tabs has normally mounted already; re-sync after the current
        // stack in case init raced its DOMContentLoaded listener.
        setTimeout(() => {
            if (this._sohFixPending && this._detectActiveTab() !== 'battery') this._openSohFix();
            this.syncViewLifecycle();
        }, 0);

        console.log('[Performance] Initialized');
    },
    
    /**
     * SOTA: Setup page lifecycle handlers for clean connect/disconnect
     */
    setupLifecycleHandlers() {
        if (this._lifecycleHandlersSetup) return;
        this._lifecycleHandlersSetup = true;

        // Handle page unload (close tab, navigate away)
        window.addEventListener('beforeunload', () => {
            this.stopPolling();
        });

        // Internal Performance bottom-tab changes. The event is emitted after
        // app-tabs has applied [hidden], so chart sizing and visibility tests
        // observe the new layout.
        document.addEventListener('ot-tabs:active-changed', (event) => {
            const id = event && event.detail ? event.detail.id : null;
            if (id && id !== 'battery') this._sohFixPending = false;
            this.syncViewLifecycle(id);
            requestAnimationFrame(() => this.resizeCharts());
        });

        // Handle visibility change (tab switch, minimize)
        document.addEventListener('visibilitychange', () => {
            console.log('[Performance] Visibility:', document.hidden ? 'hidden' : 'visible');
            this.syncViewLifecycle();
        });

        // Handle page hide (mobile browsers)
        window.addEventListener('pagehide', () => {
            this.stopPolling();
        });
        window.addEventListener('pageshow', () => {
            this.syncViewLifecycle();
        });
        if (window.BYD && BYD.offline && typeof BYD.offline.onReconnect === 'function') {
            BYD.offline.onReconnect(() => {
                // Restart only the report pollers owned by the visible subview.
                this.stopAncillaryPolling();
                this.syncViewLifecycle();
            });
        }
    },

    _detectActiveTab() {
        const activeButton = document.querySelector(
            '.bottom-tabs .bottom-tab.is-active[data-tab-target]');
        if (activeButton) return activeButton.getAttribute('data-tab-target');
        const visiblePanel = document.querySelector('[data-tab]:not([hidden])');
        return visiblePanel ? visiblePanel.getAttribute('data-tab') : 'battery';
    },

    _pageIsVisible() {
        return !document.hidden;
    },

    _shouldRunRealtime() {
        return this._pageIsVisible()
            && (this._activeTab === 'system' || this._activeTab === 'live');
    },

    _shouldRunTop() {
        return this._pageIsVisible() && this._activeTab === 'system';
    },

    syncViewLifecycle(activeTab) {
        this._activeTab = activeTab || this._detectActiveTab();
        const generation = ++this._lifecycleGeneration;

        if (!this._pageIsVisible()) {
            this.stopRealtimePolling();
            this.stopAncillaryPolling();
            this.stopTopPolling();
            this.disconnect();
            return;
        }

        this.startAncillaryPolling();

        if (this._shouldRunRealtime()) {
            this.startRealtimeForGeneration(generation);
        } else {
            this.stopRealtimePolling();
            this.disconnect();
            this.setMonitoringStatus(false);
        }

        if (this._shouldRunTop()) this.startTopPolling();
        else this.stopTopPolling();
    },

    async startRealtimeForGeneration(generation) {
        const connected = await this.connect(generation);
        if (!connected
                || generation !== this._lifecycleGeneration
                || !this._shouldRunRealtime()) {
            return;
        }
        this.startPolling();
    },
    
    /**
     * SOTA: Connect to backend - registers client and starts monitoring
     */
    async connect(lifecycleGeneration) {
        if (this.isConnected) return true;
        const attempt = ++this._connectAttempt;
        
        try {
            const res = await fetch('/api/performance/connect', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ clientId: this.clientId })
            });
            
            if (res.ok) {
                const data = await res.json();
                const stillWanted = attempt === this._connectAttempt
                    && (lifecycleGeneration === undefined
                        || lifecycleGeneration === this._lifecycleGeneration)
                    && this._shouldRunRealtime();
                if (!stillWanted) {
                    this._sendDisconnect(data.clientId);
                    return false;
                }
                this.clientId = data.clientId;
                this.isConnected = true;
                
                // Start heartbeat
                this.startHeartbeat();
                
                console.log('[Performance] Connected as:', this.clientId, 
                    '(active clients:', data.activeClients + ')');
                return true;
            }
        } catch (e) {
            console.error('[Performance] Connect failed:', e);
        }
        return false;
    },
    
    /**
     * SOTA: Disconnect from backend - unregisters client
     */
    async disconnect() {
        // Invalidate a connect response that may still be in flight.
        this._connectAttempt++;
        
        // Stop heartbeat
        this.stopHeartbeat();

        if (!this.isConnected || !this.clientId) return;
        const clientId = this.clientId;
        this.isConnected = false;
        this._sendDisconnect(clientId);
        console.log('[Performance] Disconnected:', clientId);
    },

    _sendDisconnect(clientId) {
        if (!clientId) return;
        try {
            const data = JSON.stringify({ clientId: clientId });
            if (navigator.sendBeacon) {
                navigator.sendBeacon('/api/performance/disconnect', data);
            } else {
                fetch('/api/performance/disconnect', {
                    method: 'POST',
                    headers: { 'Content-Type': 'application/json' },
                    body: data,
                    keepalive: true
                }).catch(() => {});
            }
        } catch (e) {
            console.error('[Performance] Disconnect failed:', e);
        }
    },
    
    /**
     * SOTA: Start heartbeat to keep connection alive
     */
    startHeartbeat() {
        if (this.heartbeatInterval) return;
        
        this.heartbeatInterval = setInterval(async () => {
            if (!this.clientId || !this.isConnected || !this._shouldRunRealtime()) return;
            
            try {
                await fetch('/api/performance/heartbeat', {
                    method: 'POST',
                    headers: { 'Content-Type': 'application/json' },
                    body: JSON.stringify({ clientId: this.clientId })
                });
            } catch (e) {
                console.warn('[Performance] Heartbeat failed:', e);
            }
        }, this.HEARTBEAT_INTERVAL);
    },
    
    /**
     * SOTA: Stop heartbeat
     */
    stopHeartbeat() {
        if (this.heartbeatInterval) {
            clearInterval(this.heartbeatInterval);
            this.heartbeatInterval = null;
        }
    },
    
    initCharts() {
        this.charts.cpu = this.createChart('cpuChart', 'cpu');
        this.charts.mem = this.createChart('memChart', 'mem');
        this.charts.gpu = this.createChart('gpuChart', 'gpu');
        this.charts.soc = this.createChart('socChart', 'soc');
        this.charts.voltage = this.createChart('voltageChart', 'voltage');
        this.charts.thermal = this.createChart('thermalChart', 'thermal');
        this.charts.dataUsage = this.createChart('dataUsageChart', 'dataUsage');

        // Setup IntersectionObserver for charts that may be below the fold on mobile
        this._setupVisibilityObserver();
    },

    /**
     * Track canvases that need re-rendering when they become visible.
     * On mobile, charts below the fold have 0x0 dimensions at render time.
     */
    _pendingVisibilityRenders: {},

    _setupVisibilityObserver() {
        if (!('IntersectionObserver' in window)) return;

        this._visibilityObserver = new IntersectionObserver((entries) => {
            entries.forEach(entry => {
                if (entry.isIntersecting) {
                    const canvasId = entry.target.id;
                    const chartType = this._pendingVisibilityRenders[canvasId];
                    if (chartType) {
                        delete this._pendingVisibilityRenders[canvasId];
                        // Small delay to ensure layout is complete
                        requestAnimationFrame(() => this.renderChartByType(chartType));
                    }
                }
            });
        }, { threshold: 0.1 });
    },

    _scheduleVisibilityRender(canvasId, chartType) {
        if (this._pendingVisibilityRenders[canvasId]) return; // already scheduled
        this._pendingVisibilityRenders[canvasId] = chartType;

        const canvas = document.getElementById(canvasId);
        if (canvas && this._visibilityObserver) {
            this._visibilityObserver.observe(canvas);
        }
    },

    createChart(canvasId, chartType) {
        const canvas = document.getElementById(canvasId);
        if (!canvas) return null;

        const ctx = canvas.getContext('2d');
        const dpr = window.devicePixelRatio || 1;
        const rect = canvas.getBoundingClientRect();

        canvas.width = rect.width * dpr;
        canvas.height = rect.height * dpr;
        ctx.scale(dpr, dpr);
        
        // Setup interactive events (only once per canvas)
        if (!canvas._interactionSetup) {
            this.setupChartInteraction(canvas, chartType);
            canvas._interactionSetup = true;
        }
        
        return { canvas, ctx, width: rect.width, height: rect.height, type: chartType };
    },
    
    /**
     * SOTA: Setup mouse/touch interaction for crosshair tooltips
     */
    setupChartInteraction(canvas, chartType) {
        const self = this;
        
        // Mouse move handler
        canvas.addEventListener('mousemove', (e) => {
            const rect = canvas.getBoundingClientRect();
            const x = e.clientX - rect.left;
            const y = e.clientY - rect.top;
            self.handleChartHover(chartType, x, y, rect.width, rect.height);
        });
        
        // Mouse leave handler
        canvas.addEventListener('mouseleave', () => {
            self.tooltip.visible = false;
            self.tooltip.chartId = null;
            self.renderChartByType(chartType);
        });
        
        // Touch support - need touchstart to initiate tracking
        canvas.addEventListener('touchstart', (e) => {
            e.preventDefault();
            const rect = canvas.getBoundingClientRect();
            const touch = e.touches[0];
            const x = touch.clientX - rect.left;
            const y = touch.clientY - rect.top;
            self.handleChartHover(chartType, x, y, rect.width, rect.height);
        }, { passive: false });
        
        canvas.addEventListener('touchmove', (e) => {
            e.preventDefault();
            const rect = canvas.getBoundingClientRect();
            const touch = e.touches[0];
            const x = touch.clientX - rect.left;
            const y = touch.clientY - rect.top;
            self.handleChartHover(chartType, x, y, rect.width, rect.height);
        }, { passive: false });
        
        canvas.addEventListener('touchend', () => {
            // Keep tooltip visible for a moment on touch end, then hide
            setTimeout(() => {
                self.tooltip.visible = false;
                self.tooltip.chartId = null;
                self.renderChartByType(chartType);
            }, 1500); // Keep visible for 1.5s after touch ends
        });
        
        canvas.addEventListener('touchcancel', () => {
            self.tooltip.visible = false;
            self.tooltip.chartId = null;
            self.renderChartByType(chartType);
        });
    },
    
    /**
     * Handle hover on chart - calculate data index and show tooltip
     */
    handleChartHover(chartType, mouseX, mouseY, width, height) {
        const padding = { top: 10, right: 10, bottom: 25, left: 40 };
        const chartWidth = width - padding.left - padding.right;
        
        // Check if mouse is within chart area
        if (mouseX < padding.left || mouseX > width - padding.right) {
            this.tooltip.visible = false;
            this.renderChartByType(chartType);
            return;
        }
        
        // Calculate data index based on mouse position
        const relativeX = mouseX - padding.left;
        let dataIndex;
        
        if (chartType === 'soc') {
            // SOC chart uses time-based positioning. renderSocChart draws with
            // its own padding (left:45/right:15), not the shared 40/10 above,
            // so recompute the x mapping against the real plot area — same
            // pattern as the dataUsage special case below.
            const history = this.socData.history;
            if (!history || history.length < 2) return;
            const socPadLeft = 45, socPadRight = 15;
            const socChartW = width - socPadLeft - socPadRight;
            if (mouseX < socPadLeft || mouseX > width - socPadRight) {
                this.tooltip.visible = false; this.renderChartByType(chartType); return;
            }
            const timeStart = history[0].t;
            const timeEnd = history[history.length - 1].t;
            const targetTime = timeStart
                + ((mouseX - socPadLeft) / socChartW) * (timeEnd - timeStart);
            dataIndex = this.findClosestTimeIndex(history, targetTime);
        } else if (chartType === 'voltage' || chartType === 'thermal') {
            const { history: rawHistory, hours } = this._batteryChartData(chartType);
            const history = this._filterBatteryHistory(rawHistory, hours);
            if (history.length < 2) return;
            const { left, right } = this._batteryChartPadding();
            if (mouseX < left || mouseX > width - right) {
                this.tooltip.visible = false; this.renderChartByType(chartType); return;
            }
            const timeStart = history[0].t;
            const timeEnd = history[history.length - 1].t;
            const targetTime = timeStart
                + ((mouseX - left) / (width - left - right)) * (timeEnd - timeStart);
            dataIndex = this.findClosestTimeIndex(history, targetTime);
        } else if (chartType === 'dataUsage') {
            // Discrete daily BARS (not a time-series line). The bar chart uses its
            // own padding (left:55) and slot geometry, so recompute against those
            // rather than the shared padding above. Map mouseX → day-bar index.
            var duDays = (this.dataUsageData && this.dataUsageData.days) || [];
            if (!duDays.length) { this.tooltip.visible = false; return; }
            var duPadLeft = 55, duPadRight = 15;
            var duChartW = width - duPadLeft - duPadRight;
            if (mouseX < duPadLeft || mouseX > width - duPadRight) {
                this.tooltip.visible = false; this.renderDataUsageChart(); return;
            }
            var duSlot = duChartW / duDays.length;
            dataIndex = Math.floor((mouseX - duPadLeft) / duSlot);
            dataIndex = Math.max(0, Math.min(duDays.length - 1, dataIndex));
        } else {
            // Real-time charts use index-based positioning
            const data = this.getChartData(chartType);
            if (!data || data.length === 0) return;

            dataIndex = Math.round((relativeX / chartWidth) * (data[0].length - 1));
            dataIndex = Math.max(0, Math.min(data[0].length - 1, dataIndex));
        }

        this.tooltip.visible = true;
        this.tooltip.chartId = chartType;
        this.tooltip.x = mouseX;
        this.tooltip.y = mouseY;
        this.tooltip.dataIndex = dataIndex;
        
        this.renderChartByType(chartType);
    },
    
    /**
     * Find closest index in time-series data
     */
    findClosestTimeIndex(history, targetTime) {
        let closest = 0;
        let minDiff = Math.abs(history[0].t - targetTime);
        
        for (let i = 1; i < history.length; i++) {
            const diff = Math.abs(history[i].t - targetTime);
            if (diff < minDiff) {
                minDiff = diff;
                closest = i;
            }
        }
        return closest;
    },
    
    /**
     * Get chart data arrays by type
     */
    getChartData(chartType) {
        switch (chartType) {
            case 'cpu':
                return [this.history.cpuSystem, this.history.cpuApp];
            case 'mem':
                return [this.history.memSystem, this.history.memApp];
            case 'gpu':
                return [this.history.gpu];
            default:
                return null;
        }
    },
    
    /**
     * Render specific chart by type
     */
    renderChartByType(chartType) {
        switch (chartType) {
            case 'cpu':
                this.renderChart(this.charts.cpu, [
                    { data: this.history.cpuSystem, color: this.colors.system, label: BYD.i18n.t('performance.legend_system') },
                    { data: this.history.cpuApp, color: this.colors.app, label: BYD.i18n.t('performance.legend_app') }
                ]);
                break;
            case 'mem':
                this.renderChart(this.charts.mem, [
                    { data: this.history.memSystem, color: this.colors.system, label: BYD.i18n.t('performance.legend_system') },
                    { data: this.history.memApp, color: this.colors.app, label: BYD.i18n.t('performance.legend_app') }
                ]);
                break;
            case 'gpu':
                this.renderChart(this.charts.gpu, [
                    { data: this.history.gpu, color: this.colors.gpu, label: BYD.i18n.t('performance.card_gpu') }
                ]);
                break;
            case 'soc':
                this.renderSocChart();
                break;
            case 'voltage':
                this.renderVoltageChart();
                break;
            case 'thermal':
                this.renderThermalChart();
                break;
            case 'dataUsage':
                this.renderDataUsageChart();
                break;
        }
    },

    resizeCharts() {
        Object.keys(this.charts).forEach(key => {
            const canvasId = key === 'cpu' ? 'cpuChart' : key === 'mem' ? 'memChart' : key === 'gpu' ? 'gpuChart' : key === 'soc' ? 'socChart' : key === 'voltage' ? 'voltageChart' : key === 'thermal' ? 'thermalChart' : key + 'Chart';
            const canvas = document.getElementById(canvasId);
            if (canvas) {
                const rect = canvas.getBoundingClientRect();
                if (rect.width > 0 && rect.height > 0) {
                    this.charts[key] = this.createChart(canvasId, key);
                }
            }
        });
        this.renderAllCharts();
        this.renderSocChart();
        this.renderVoltageChart();
        this.renderThermalChart();
        this.renderDataUsageChart();
    },

    startPolling() {
        if (this.pollInterval || !this._shouldRunRealtime()) return;
        this.fetchData();
        this.pollInterval = setInterval(() => {
            if (this._shouldRunRealtime()) this.fetchData();
            else this.syncViewLifecycle();
        }, this.UPDATE_INTERVAL);
    },

    stopRealtimePolling() {
        if (this.pollInterval) {
            clearInterval(this.pollInterval);
            this.pollInterval = null;
        }
    },

    _shouldRunBatteryReports() {
        return this._pageIsVisible() && this._activeTab === 'battery';
    },

    _shouldRunDataReports() {
        return this._pageIsVisible() && this._activeTab === 'data';
    },

    startAncillaryPolling() {
        // Keep the existing one-minute cadence, but only for the cards that
        // can actually be seen. Every new owner gets an immediate refresh.
        if (this._shouldRunBatteryReports()) {
            if (!this.socPollInterval) {
                this.socPollInterval = setInterval(
                    () => this._shouldRunBatteryReports() && this.fetchSocHistory(),
                    this.SOC_UPDATE_INTERVAL);
                this.fetchSocHistory();
            }
            if (!this.batteryHealthPollInterval) {
                this.batteryHealthPollInterval = setInterval(
                    () => this._shouldRunBatteryReports() && this.fetchBatteryHealth(),
                    this.SOC_UPDATE_INTERVAL);
                this.fetchBatteryHealth();
            }
            if (!this.sohPollInterval) {
                this.sohPollInterval = setInterval(
                    () => this._shouldRunBatteryReports() && this.fetchSohStatus(),
                    this.SOC_UPDATE_INTERVAL);
                this.fetchSohStatus();
            }
        } else {
            this.stopBatteryReportPolling();
        }

        if (this._shouldRunDataReports()) {
            if (!this.dataUsagePollInterval) {
                this.dataUsagePollInterval = setInterval(
                    () => this._shouldRunDataReports() && this.fetchDataUsage(),
                    this.SOC_UPDATE_INTERVAL);
                this.fetchDataUsage();
            }
        } else {
            this.stopDataReportPolling();
        }
    },

    stopBatteryReportPolling() {
        if (this.socPollInterval) {
            clearInterval(this.socPollInterval);
            this.socPollInterval = null;
        }
        if (this.batteryHealthPollInterval) {
            clearInterval(this.batteryHealthPollInterval);
            this.batteryHealthPollInterval = null;
        }
        if (this.sohPollInterval) {
            clearInterval(this.sohPollInterval);
            this.sohPollInterval = null;
        }
    },

    stopDataReportPolling() {
        if (this.dataUsagePollInterval) {
            clearInterval(this.dataUsagePollInterval);
            this.dataUsagePollInterval = null;
        }
    },

    stopAncillaryPolling() {
        this.stopBatteryReportPolling();
        this.stopDataReportPolling();
    },

    stopPolling() {
        this._lifecycleGeneration++;
        this.stopRealtimePolling();
        this.stopAncillaryPolling();
        this.stopTopPolling();
        this.disconnect();
    },

    startTopPolling() {
        if (this.topPollInterval || !this._shouldRunTop()) return;
        this._setTopLiveState(true);
        this.fetchTopSnapshot();
        this.topPollInterval = setInterval(() => {
            if (this._shouldRunTop()) this.fetchTopSnapshot();
            else this.syncViewLifecycle();
        }, this.TOP_UPDATE_INTERVAL);
    },

    stopTopPolling() {
        if (this.topPollInterval) {
            clearInterval(this.topPollInterval);
            this.topPollInterval = null;
        }
        this._topRequestGeneration++;
        this._topRequestInFlight = false;
        this._setTopLiveState(false);
        const refresh = document.getElementById('topRefreshButton');
        if (refresh) refresh.disabled = !this._shouldRunTop();
    },

    refreshTopNow() {
        if (!this._shouldRunTop()) return;
        this.fetchTopSnapshot();
    },

    async fetchTopSnapshot() {
        if (!this._shouldRunTop() || this._topRequestInFlight) return;
        const generation = this._topRequestGeneration;
        this._topRequestInFlight = true;
        const refresh = document.getElementById('topRefreshButton');
        if (refresh) refresh.disabled = true;

        try {
            const response = await fetch('/api/performance/top?limit=14', {
                cache: 'no-store'
            });
            const data = response.ok ? await response.json() : null;
            if (generation !== this._topRequestGeneration || !this._shouldRunTop()) return;
            if (!data || data.available === false) {
                this.renderTopUnavailable(data && data.error);
                return;
            }
            this.renderTopSnapshot(data);
        } catch (e) {
            if (generation === this._topRequestGeneration && this._shouldRunTop()) {
                this.renderTopUnavailable(e && e.message);
            }
        } finally {
            if (generation === this._topRequestGeneration) {
                this._topRequestInFlight = false;
                if (refresh) refresh.disabled = !this._shouldRunTop();
            }
        }
    },

    _setTopLiveState(live) {
        const badge = document.getElementById('topLiveBadge');
        if (!badge) return;
        badge.classList.toggle('is-live', !!live);
        badge.textContent = live
            ? ((BYD.i18n && BYD.i18n.t) ? BYD.i18n.t('performance.live') : 'Live')
            : ((BYD.i18n && BYD.i18n.t) ? BYD.i18n.t('performance.paused') : 'Paused');
    },

    renderTopUnavailable(error) {
        this._setText('topTasks', '--');
        this._setText('topTasksDetail', '--');
        this._setText('topSwap', '--');
        this._setText('topSwapDetail', '--');
        this._setText('topUpdated', error
            ? ((BYD.i18n && BYD.i18n.t) ? BYD.i18n.t('performance.unavailable') : 'Unavailable')
            : ((BYD.i18n && BYD.i18n.t) ? BYD.i18n.t('performance.waiting') : 'Waiting'));
        const rows = document.getElementById('topProcessRows');
        if (rows) {
            rows.textContent = '';
            const empty = document.createElement('div');
            empty.className = 'process-empty';
            empty.textContent = (BYD.i18n && BYD.i18n.t)
                ? BYD.i18n.t('performance.process_unavailable')
                : 'Process data unavailable';
            if (error) empty.title = error;
            rows.appendChild(empty);
        }
    },

    renderTopSnapshot(data) {
        const tasks = data.tasks || {};
        const swap = data.swap || {};
        this._setText(
            'topTasks',
            tasks.running != null && tasks.total != null
                ? tasks.running + ' / ' + tasks.total
                : '--');
        let tasksDetail = '--';
        if (tasks.sleeping != null) {
            tasksDetail = (BYD.i18n && BYD.i18n.t)
                ? BYD.i18n.t('performance.tasks_sleeping', { n: tasks.sleeping })
                : tasks.sleeping + ' sleeping';
            if (tasks.zombie) {
                // plural() returns the key itself when the active catalog lacks it.
                const zombie = (BYD.i18n && BYD.i18n.plural)
                    ? BYD.i18n.plural('performance.tasks_zombie', tasks.zombie)
                    : null;
                tasksDetail += ' · ' + (zombie && zombie !== 'performance.tasks_zombie'
                    ? zombie
                    : tasks.zombie + ' zombie');
            }
        }
        this._setText('topTasksDetail', tasksDetail);
        this._setText(
            'topSwap',
            swap.usedBytes != null ? this.formatBytes(swap.usedBytes) : '--');
        this._setText(
            'topSwapDetail',
            swap.totalBytes != null
                ? ((BYD.i18n && BYD.i18n.t)
                    ? BYD.i18n.t('performance.swap_total', { size: this.formatBytes(swap.totalBytes) })
                    : this.formatBytes(swap.totalBytes) + ' total')
                : '--');
        this._setText('topSource', data.source || 'top -b -n 1');

        const sampledAt = Number(data.timestamp);
        const duration = Number(data.durationMs);
        let updated = isFinite(sampledAt)
            ? new Date(sampledAt).toLocaleTimeString((BYD.i18n && BYD.i18n.getLang) ? BYD.i18n.getLang() : [])
            : ((BYD.i18n && BYD.i18n.t) ? BYD.i18n.t('performance.meta_updated') : 'Updated');
        if (isFinite(duration)) updated += ' · ' + Math.round(duration) + ' ms';
        this._setText('topUpdated', updated);

        const rows = document.getElementById('topProcessRows');
        if (!rows) return;
        rows.textContent = '';
        const processes = Array.isArray(data.processes)
            ? data.processes.filter((process) => !process.isSampler)
            : [];
        if (!processes.length) {
            const empty = document.createElement('div');
            empty.className = 'process-empty';
            empty.textContent = (BYD.i18n && BYD.i18n.t)
                ? BYD.i18n.t('performance.no_process_rows')
                : 'No process rows returned';
            rows.appendChild(empty);
            return;
        }

        processes.forEach((process) => {
            const row = document.createElement('div');
            row.className = 'process-row' + (process.isOverdrive ? ' is-overdrive' : '');
            row.setAttribute('role', 'row');

            const main = document.createElement('div');
            main.setAttribute('role', 'cell');
            const command = document.createElement('div');
            command.className = 'process-command';
            command.textContent = process.command || 'unknown';
            command.title = process.command || '';
            const detail = document.createElement('div');
            detail.className = 'process-detail';
            detail.textContent = (process.state || '?')
                + ' · ' + (process.cpuTime || '--')
                + ' · ' + (process.user || '--')
                + ' · PID ' + (process.pid != null ? process.pid : '--')
                + ' · RES ' + this.formatBytes(process.residentBytes || 0);
            main.appendChild(command);
            main.appendChild(detail);

            const cpuCell = document.createElement('div');
            cpuCell.setAttribute('role', 'cell');
            const cpuValue = document.createElement('div');
            cpuValue.className = 'process-cpu-value';
            const processCpu = Number(process.cpuPercent) || 0;
            cpuValue.textContent = this._formatOne(processCpu) + '%';
            const cpuTrack = document.createElement('div');
            cpuTrack.className = 'process-cpu-track';
            const cpuFill = document.createElement('div');
            cpuFill.className = 'process-cpu-fill';
            cpuFill.style.width = Math.max(2, Math.min(100, processCpu)) + '%';
            if (processCpu >= 100) cpuFill.style.background = 'var(--danger)';
            else if (processCpu >= 60) cpuFill.style.background = 'var(--warning)';
            cpuTrack.appendChild(cpuFill);
            cpuCell.appendChild(cpuValue);
            cpuCell.appendChild(cpuTrack);

            const memoryCell = this._processNumberCell(
                this._formatOne(Number(process.memoryPercent) || 0) + '%',
                'process-memory');
            const residentCell = this._processNumberCell(
                this.formatBytes(process.residentBytes || 0),
                'process-resident');
            const userCell = this._processNumberCell(process.user || '--', 'process-user');
            const pidCell = this._processNumberCell(
                process.pid != null ? String(process.pid) : '--',
                'process-pid');

            row.appendChild(main);
            row.appendChild(cpuCell);
            row.appendChild(memoryCell);
            row.appendChild(residentCell);
            row.appendChild(userCell);
            row.appendChild(pidCell);
            rows.appendChild(row);
        });
    },

    _processNumberCell(text, className) {
        const cell = document.createElement('div');
        cell.className = 'process-number ' + className;
        cell.setAttribute('role', 'cell');
        cell.textContent = text;
        return cell;
    },

    _setText(id, text) {
        const element = document.getElementById(id);
        if (element) element.textContent = text;
    },

    _formatOne(value) {
        if (!isFinite(value)) return '--';
        return this._localNum(value, 0, 1);
    },
    
    async fetchData() {
        if (!this._shouldRunRealtime()) return;
        try {
            const res = await fetch('/api/performance');
            if (res.ok) {
                const data = await res.json();
                if (!this._shouldRunRealtime()) return;
                this.updateUI(data);
            }
        } catch (e) {
            console.error('[Performance] Fetch error:', e);
            // Update monitoring status
            this.setMonitoringStatus(false);
        }
    },
    
    updateUI(data) {
        if (!data || data.error) {
            this.setMonitoringStatus(false);
            return;
        }
        
        this.setMonitoringStatus(true);
        
        // Update CPU metrics
        if (data.cpu) {
            // The CPU card shows TWO representations so neither is ambiguous:
            //
            //   PRIMARY (headline + bar + graph): WHOLE-DEVICE % (0-100, 100% =
            //   the entire machine). Intuitive — app ≤ system always, the bar
            //   can't peg, and a viewer reads "how much of my head unit is
            //   busy". This is the big number.
            //
            //   SECONDARY (mono "top ·" line): TOP-STYLE per-core % (100% = one
            //   core, ceiling = cores × 100) so it cross-checks against a live
            //   `top`. The core count and the cores×100 ceiling are shown
            //   explicitly so "app 320%" can't confuse anyone.
            //
            // cores is auto-detected daemon-side; default 1 (no scaling) for
            // older daemons that don't send it, preserving prior behaviour.
            var cores = data.cpu.cores || 1;

            // Whole-device (primary). data.cpu.app arrives per-core, so ÷cores.
            var appWholeDevice = data.cpu.app / cores;
            var systemWholeDevice = data.cpu.system; // already 0-100

            // Top-style (secondary). data.cpu.system is whole-device, so ×cores.
            var systemPerCore = data.cpu.system * cores;

            // Primary headline + bar + status — all whole-device 0-100.
            this.updateMetric('cpuValue', systemWholeDevice, '');   // system, % of device
            this.updateMetric('cpuAppValue', appWholeDevice, '');   // app, % of device
            this.updateBar('cpuBar', systemWholeDevice);
            // Show current / max so thermal throttling is self-evident: when the
            // current freq sits well below max under load (and temp is high) the
            // SoC is throttling — which drags the whole head-unit UI on this
            // shared SDM665, not just OverDrive. maxFreqMhz is the static hardware
            // ceiling; omitted (0) on kernels that don't expose it.
            if (data.cpu.maxFreqMhz) {
                this.updateMetric('cpuFreq', data.cpu.freqMhz + ' / ' + data.cpu.maxFreqMhz, ' MHz');
            } else {
                this.updateMetric('cpuFreq', data.cpu.freqMhz, ' MHz');
            }
            this.updateMetric('cpuTemp', data.cpu.tempC > 0 ? data.cpu.tempC : '--', '°C');
            this.setCardStatus('cpuCard', systemWholeDevice);

            // Secondary top-style line — matches `top`, with explicit context.
            this.updateMetric('cpuTopApp', data.cpu.app, '');       // per-core, matches `top`
            this.updateMetric('cpuTopSys', systemPerCore, '');      // per-core
            var topEl = document.getElementById('cpuCores');
            if (topEl) topEl.textContent = cores;
            var maxEl = document.getElementById('cpuTopMax');
            if (maxEl) maxEl.textContent = cores * 100;

            // Chart shares a fixed 0-100 axis (drawLine maps value/100), so push
            // whole-device values — system line never clips, both series
            // directly comparable, app sits below system as it physically must.
            this.pushHistory('cpuSystem', systemWholeDevice);
            this.pushHistory('cpuApp', appWholeDevice);
        }
        
        // Update Memory metrics
        if (data.memory) {
            this.updateMetric('memValue', data.memory.usagePercent, '');
            const memUsed = Math.round(data.memory.usedMb);
            const memTotal = Math.round(data.memory.totalMb);
            const usedTotal = { used: isNaN(memUsed) ? '--' : memUsed, total: isNaN(memTotal) ? '--' : memTotal };
            const usedTotalText = BYD.i18n.t('performance.card_used_total_mb', usedTotal);
            this.updateElement('memUsedTotal', usedTotalText && usedTotalText !== 'performance.card_used_total_mb'
                ? usedTotalText : usedTotal.used + ' / ' + usedTotal.total + ' MB');
            this.updateBar('memBar', data.memory.usagePercent);
            this.updateMetric('memTemp', data.memory.tempC > 0 ? data.memory.tempC : '--', '°C');
            
            // App memory breakdown, in MB with the catalog unit ("312,4 Mo" in French)
            const appTotal = data.memory.appTotalMb;
            const appNative = data.memory.appNativeMb;
            const appJava = data.memory.appJavaMb;
            this.updateElement('appMemTotal', this._mbText(appTotal));
            this.updateElement('appMemNative', this._mbText(appNative));
            this.updateElement('appMemJava', this._mbText(appJava));
            this.setCardStatus('memCard', data.memory.usagePercent);
            
            // Update history
            this.pushHistory('memSystem', data.memory.usagePercent);
            // App memory as percentage of total system memory for meaningful comparison
            const appMemMb = appTotal || 0;
            const totalMemMb = data.memory.totalMb || 1;
            const appMemPercent = Math.min(100, (appMemMb / totalMemMb) * 100);
            this.pushHistory('memApp', appMemPercent);
        }
        
        // Update GPU metrics
        if (data.gpu) {
            this.updateMetric('gpuValue', data.gpu.usage || 0, '');
            // Honesty marker (issue #173): when the value is a hardcoded
            // freq-ratio guess (no busy counter AND no readable max-freq, e.g.
            // BYD 2602 firmware → gpuclk/650 = a constant 92.3%), flag it via a
            // tooltip so a reader doesn't mistake the estimate for a real load.
            // The displayed number is unchanged.
            const gpuValueEl = document.getElementById('gpuValue');
            if (gpuValueEl) {
                if (data.gpu.usageSource === 'freq_ratio_hardcoded') {
                    gpuValueEl.title = (BYD.i18n && BYD.i18n.t && BYD.i18n.t('performance.gpu_estimated_title'))
                        || 'Estimated from clock ratio (no GPU busy counter available on this firmware) — not a measured load.';
                    gpuValueEl.classList.add('estimated');
                } else {
                    gpuValueEl.removeAttribute('title');
                    gpuValueEl.classList.remove('estimated');
                }
            }
            this.updateBar('gpuBar', data.gpu.usage || 0);
            this.updateMetric('gpuFreq', (data.gpu.freqMhz ? data.gpu.freqMhz.toFixed(0) : '--'), ' MHz');
            this.updateMetric('gpuTemp', data.gpu.tempC || '--', '°C');

            // SOTA: Frequency-aware GPU health highlighting
            // High usage at low freq = efficient (governor doing its job)
            // High usage at high freq = needs optimization
            this.updateGpuHealth(data.gpu.usage || 0, data.gpu.freqMhz || 0);

            // Update history
            this.pushHistory('gpu', data.gpu.usage || 0);
        }
        
        // Update App metrics
        if (data.app) {
            this.updateMetric('threadCount', data.app.threads, '');
            this.updateMetric('openFds', data.app.openFds, '');
            this.updateMetric('gcCount', data.app.gcCount, '');
        }
        
        // Render charts
        this.renderAllCharts();
    },
    
    updateMetric(id, value, suffix) {
        const el = document.getElementById(id);
        if (el) {
            if (typeof value === 'number' && !isNaN(value)) {
                // Format number: show 1 decimal place, remove trailing .0
                el.textContent = this._localNum(value, 0, 1) + (suffix || '');
            } else if (value === '--' || value == null || value === '') {
                // Placeholder value
                el.textContent = '--' + (suffix || '');
            } else if (typeof value === 'string') {
                // Avoid double suffix (e.g., "50%%" when value already contains %)
                const cleanValue = value.replace(/%+$/, '').replace(/°C+$/, '').replace(/ MHz+$/, '').replace(/ MB+$/, '');
                el.textContent = cleanValue + (suffix || '');
            } else {
                el.textContent = '--' + (suffix || '');
            }
        }
    },
    
    updateBar(id, percent) {
        const el = document.getElementById(id);
        if (el) {
            el.style.width = Math.min(100, Math.max(0, percent)) + '%';
            el.classList.remove('warning', 'danger');
            if (percent > 90) el.classList.add('danger');
            else if (percent > 70) el.classList.add('warning');
        }
    },
    
    setCardStatus(id, percent) {
        const el = document.getElementById(id);
        if (el) {
            el.classList.remove('warning', 'danger');
            if (percent > 90) el.classList.add('danger');
            else if (percent > 70) el.classList.add('warning');
        }
    },
    
    setMonitoringStatus(active) {
        const dot = document.getElementById('monitoringDot');
        const text = document.getElementById('monitoringText');
        if (dot) dot.classList.toggle('inactive', !active);
        if (text) text.textContent = active ? BYD.i18n.t('performance.monitoring_active') : BYD.i18n.t('performance.monitoring_offline');
    },
    
    /**
     * SOTA: Frequency-aware GPU health highlighting with oscillation detection
     * 
     * In mobile SoCs, utilization % is actually a FREQUENCY RATIO:
     * - Usage = Current Freq / Max Freq (e.g., 320/650 = 49%)
     * 
     * The "sawtooth" oscillation pattern (49% → 92% → 49%) is NORMAL:
     * 1. Workload arrives (camera frame)
     * 2. GPU boosts to high freq to process quickly
     * 3. GPU drops back to idle freq ("race to idle")
     * This is called Dynamic Frequency Scaling and is battery-efficient.
     * 
     * When to worry:
     * - Locked at high usage (92%+) for extended periods = overloaded
     * - Oscillating is healthy, locked high is not
     */
    
    // Track recent GPU values for oscillation detection
    gpuRecentValues: [],
    GPU_OSCILLATION_WINDOW: 10, // Check last 10 samples

    updateGpuHealth(usage, freqMhz) {
        const card = document.getElementById('gpuCard');
        const badge = document.getElementById('gpuStatusBadge');
        const hint = document.getElementById('gpuHealthHint');
        const hintText = document.getElementById('gpuHintText');
        const subtitle = document.getElementById('gpuSubtitle');
        
        if (!card || !badge || !hint) return;
        
        // Track recent values for oscillation detection
        this.gpuRecentValues.push(usage);
        if (this.gpuRecentValues.length > this.GPU_OSCILLATION_WINDOW) {
            this.gpuRecentValues.shift();
        }
        
        // Detect oscillation pattern (variance in recent values)
        const isOscillating = this.detectGpuOscillation();
        const isLockedHigh = this.detectLockedHigh();
        
        // Reset classes
        card.classList.remove('warning', 'danger');
        badge.classList.remove('efficient', 'optimal', 'heavy', 'critical');
        hint.classList.remove('efficient', 'optimal', 'heavy', 'critical');
        
        // Frequency thresholds (MHz)
        const LOW_FREQ = 350;
        const HIGH_FREQ = 500;
        
        // Usage thresholds (%)
        const HIGH_USAGE = 70;
        const CRITICAL_USAGE = 90;
        
        let status = 'idle';
        let badgeText = '';
        let hintMessage = '';
        let showHint = false;
        
        if (isLockedHigh) {
            // CRITICAL: GPU stuck at high usage - actual problem
            status = 'critical';
            badgeText = BYD.i18n.t('performance.gpu_overloaded');
            card.classList.add('danger');
            subtitle.textContent = BYD.i18n.t('performance.gpu_sub_locked_high');
            hintMessage = BYD.i18n.t('performance.gpu_hint_overloaded', {pct: usage.toFixed(0)});
            showHint = true;
        } else if (isOscillating && usage >= HIGH_USAGE) {
            // Oscillating with high peaks - this is HEALTHY
            status = 'efficient';
            badgeText = BYD.i18n.t('performance.gpu_healthy');
            subtitle.textContent = BYD.i18n.t('performance.gpu_sub_dynamic_scaling');
            hintMessage = BYD.i18n.t('performance.gpu_hint_healthy', {pct: usage.toFixed(0)});
            showHint = true;
        } else if (usage < 20 && freqMhz < LOW_FREQ) {
            // Idle - GPU barely working
            status = 'optimal';
            badgeText = BYD.i18n.t('performance.gpu_idle');
            subtitle.textContent = BYD.i18n.t('performance.gpu_sub_idle');
            showHint = false;
        } else if (usage >= HIGH_USAGE && freqMhz < LOW_FREQ) {
            // High usage at low frequency = EFFICIENT
            status = 'efficient';
            badgeText = BYD.i18n.t('performance.gpu_efficient');
            subtitle.textContent = BYD.i18n.t('performance.gpu_sub_efficient');
            hintMessage = BYD.i18n.t('performance.gpu_hint_efficient', {pct: usage.toFixed(0), freq: freqMhz.toFixed(0)});
            showHint = true;
        } else if (usage >= CRITICAL_USAGE && freqMhz >= HIGH_FREQ && !isOscillating) {
            // Critical only if NOT oscillating
            status = 'critical';
            badgeText = BYD.i18n.t('performance.gpu_heavy');
            card.classList.add('danger');
            subtitle.textContent = BYD.i18n.t('performance.gpu_sub_sustained');
            hintMessage = BYD.i18n.t('performance.gpu_hint_heavy', {pct: usage.toFixed(0), freq: freqMhz.toFixed(0)});
            showHint = true;
        } else if (usage >= HIGH_USAGE && freqMhz >= HIGH_FREQ) {
            // High usage at high freq but oscillating = normal burst
            status = 'optimal';
            badgeText = BYD.i18n.t('performance.gpu_active');
            subtitle.textContent = BYD.i18n.t('performance.gpu_sub_burst');
            showHint = false;
        } else if (freqMhz >= HIGH_FREQ) {
            // High freq but moderate usage - ramping up
            status = 'optimal';
            badgeText = BYD.i18n.t('performance.gpu_active');
            subtitle.textContent = BYD.i18n.t('performance.gpu_sub_active');
            showHint = false;
        } else {
            // Normal operation
            status = 'optimal';
            badgeText = '';
            subtitle.textContent = BYD.i18n.t('performance.gpu_sub_processing');
            showHint = false;
        }
        
        // Update badge
        if (badgeText) {
            badge.textContent = badgeText;
            badge.classList.add(status);
            badge.style.display = 'inline-block';
        } else {
            badge.style.display = 'none';
        }
        
        // Update hint
        if (showHint && hintMessage) {
            hint.classList.add(status);
            hintText.textContent = hintMessage;
            hint.style.display = 'flex';
        } else {
            hint.style.display = 'none';
        }
    },
    
    /**
     * Detect if GPU is oscillating (healthy sawtooth pattern)
     * Returns true if there's significant variance in recent values
     */
    detectGpuOscillation() {
        if (this.gpuRecentValues.length < 5) return false;
        
        const values = this.gpuRecentValues;
        const min = Math.min(...values);
        const max = Math.max(...values);
        const range = max - min;
        
        // Oscillation = range of at least 20% between min and max
        return range >= 20;
    },
    
    /**
     * Detect if GPU is locked at high usage (unhealthy)
     * Returns true if all recent values are above 85%
     */
    detectLockedHigh() {
        if (this.gpuRecentValues.length < 8) return false;
        
        // Check if ALL recent values are high (no dips)
        const allHigh = this.gpuRecentValues.every(v => v >= 85);
        const avgUsage = this.gpuRecentValues.reduce((a, b) => a + b, 0) / this.gpuRecentValues.length;
        
        return allHigh && avgUsage >= 88;
    },
    
    pushHistory(key, value) {
        if (this.history[key]) {
            this.history[key].push(value || 0);
            if (this.history[key].length > this.HISTORY_SIZE) {
                this.history[key].shift();
            }
        }
    },
    
    renderAllCharts() {
        // The renderer also restores the crosshair and tooltip for the hovered chart.
        this.renderChartByType('cpu');
        this.renderChartByType('mem');
        this.renderChartByType('gpu');
    },

    /** Draw the common 0–100% grid using the caller's chart geometry. */
    drawPercentageGrid(ctx, padding, width, chartHeight) {
        ctx.strokeStyle = this.colors.grid;
        ctx.lineWidth = 1;

        // Horizontal grid lines (0%, 25%, 50%, 75%, 100%)
        for (let i = 0; i <= 4; i++) {
            const y = padding.top + (chartHeight * i / 4);
            ctx.beginPath();
            ctx.moveTo(padding.left, y);
            ctx.lineTo(width - padding.right, y);
            ctx.stroke();

            // Y-axis labels
            ctx.fillStyle = this.colors.text;
            ctx.font = '10px Inter, sans-serif';
            ctx.textAlign = 'right';
            ctx.fillText((100 - i * 25) + '%', padding.left - 8, y + 3);
        }
    },

    renderChart(chart, series) {
        if (!chart || !chart.ctx) return;

        const { ctx, width, height, type } = chart;
        const padding = { top: 10, right: 10, bottom: 25, left: 40 };
        const chartWidth = width - padding.left - padding.right;
        const chartHeight = height - padding.top - padding.bottom;

        // Clear canvas
        ctx.clearRect(0, 0, width, height);

        this.drawPercentageGrid(ctx, padding, width, chartHeight);
        
        // X-axis labels (time)
        ctx.textAlign = 'center';
        ctx.fillText(BYD.i18n.t('performance.axis_60s'), padding.left, height - 5);
        ctx.fillText(BYD.i18n.t('performance.axis_30s'), padding.left + chartWidth / 2, height - 5);
        ctx.fillText(BYD.i18n.t('performance.time_now'), width - padding.right, height - 5);
        
        // Draw each series
        series.forEach(s => {
            this.drawLine(ctx, s.data, s.color, padding, chartWidth, chartHeight);
        });
        
        // SOTA: Draw interactive crosshair and tooltip if hovering this chart
        if (this.tooltip.visible && this.tooltip.chartId === type) {
            this.drawCrosshairAndTooltip(ctx, series, padding, chartWidth, chartHeight, width, height);
        }
    },
    
    _drawVerticalCrosshair(ctx, x, top, height) {
        ctx.beginPath();
        ctx.strokeStyle = this.colors.crosshair;
        ctx.lineWidth = 1;
        ctx.setLineDash([4, 4]);
        ctx.moveTo(x, top);
        ctx.lineTo(x, top + height);
        ctx.stroke();
        ctx.setLineDash([]);
    },

    _drawHoverPoint(ctx, x, y, color, radius) {
        ctx.beginPath();
        ctx.arc(x, y, radius, 0, Math.PI * 2);
        ctx.fillStyle = color;
        ctx.fill();
        ctx.beginPath();
        ctx.arc(x, y, radius + 2, 0, Math.PI * 2);
        ctx.strokeStyle = this.colors.textStrong;
        ctx.lineWidth = 2;
        ctx.stroke();
    },

    _drawTooltipBackground(ctx, x, y, width, height) {
        ctx.fillStyle = this.colors.tooltipBg;
        ctx.strokeStyle = this.colors.tooltipBorder;
        ctx.lineWidth = 1;
        this._drawRoundRect(ctx, x, y, width, height, 6);
        ctx.fill();
        ctx.stroke();
    },

    _drawTooltipHeading(ctx, label, x, y) {
        ctx.fillStyle = this.colors.text;
        ctx.font = '10px Inter, sans-serif';
        ctx.textAlign = 'left';
        ctx.fillText(label, x, y);
    },

    _historyTimeLabel(timestamp) {
        const date = new Date(timestamp);
        const lang = BYD.i18n.getLang();
        const time = BYD.clock.time(date, lang);
        const day = date.toLocaleDateString(lang, { month: 'short', day: 'numeric' });
        return day + ' ' + time;
    },

    // "Label: value" from the catalog, so each language sets its own spacing.
    _labelValue(label, value) {
        const v = BYD.i18n.t('common.label_value', { label: label, value: value });
        return v && v !== 'common.label_value' ? v : label + ': ' + value;
    },

    /**
     * SOTA: Draw crosshair line and tooltip with values at hover position
     */
    drawCrosshairAndTooltip(ctx, series, padding, chartWidth, chartHeight, width, height) {
        const dataIndex = this.tooltip.dataIndex;
        if (dataIndex < 0 || !series[0] || !series[0].data || dataIndex >= series[0].data.length) return;
        
        const points = series[0].data.length;
        const stepX = chartWidth / (points - 1);
        const x = padding.left + dataIndex * stepX;
        
        // Draw vertical crosshair line
        this._drawVerticalCrosshair(ctx, x, padding.top, chartHeight);
        
        // Draw data points on the crosshair
        const tooltipData = [];
        series.forEach(s => {
            if (s.data && s.data[dataIndex] !== undefined) {
                const value = s.data[dataIndex];
                const y = padding.top + chartHeight - (value / 100 * chartHeight);

                this._drawHoverPoint(ctx, x, y, s.color, 6);

                tooltipData.push({ label: s.label, value: this._localNum(value, 1, 1), color: s.color });
            }
        });
        
        // Calculate time ago
        const secondsAgo = (series[0].data.length - 1 - dataIndex);
        const timeLabel = secondsAgo === 0 ? BYD.i18n.t('performance.time_now') : BYD.i18n.t('performance.time_seconds_ago', {n: secondsAgo});
        
        // Draw tooltip box
        this.drawTooltipBox(ctx, x, padding.top + 20, tooltipData, timeLabel, width, padding);
    },
    
    /**
     * Draw tooltip box with values
     */
    drawTooltipBox(ctx, x, y, data, timeLabel, canvasWidth, padding) {
        const boxPadding = 10;
        const lineHeight = 18;
        const boxWidth = 110;
        const boxHeight = boxPadding * 2 + lineHeight * (data.length + 1);
        
        // Position tooltip to avoid overflow
        let tooltipX = x + 15;
        if (tooltipX + boxWidth > canvasWidth - padding.right) {
            tooltipX = x - boxWidth - 15;
        }
        
        this._drawTooltipBackground(ctx, tooltipX, y, boxWidth, boxHeight);
        
        // Draw time label
        this._drawTooltipHeading(ctx, timeLabel, tooltipX + boxPadding, y + boxPadding + 10);

        // Draw data values
        data.forEach((item, i) => {
            const itemY = y + boxPadding + lineHeight * (i + 1) + 10;

            // Color dot
            ctx.beginPath();
            ctx.arc(tooltipX + boxPadding + 4, itemY - 4, 4, 0, Math.PI * 2);
            ctx.fillStyle = item.color;
            ctx.fill();

            // Label and value
            ctx.fillStyle = this.colors.tooltipText;
            ctx.font = '11px Inter, sans-serif';
            ctx.fillText(item.label + ':', tooltipX + boxPadding + 14, itemY);
            
            ctx.font = 'bold 11px JetBrains Mono, monospace';
            ctx.textAlign = 'right';
            ctx.fillText(item.value + '%', tooltipX + boxWidth - boxPadding, itemY);
            ctx.textAlign = 'left';
        });
    },
    
    // The fill starts at the baseline; the stroke starts at the first sample.
    _traceSmoothCurve(ctx, count, xAt, yAt, fill) {
        for (let i = 0; i < count; i++) {
            const x = xAt(i);
            const y = yAt(i);
            if (i === 0) {
                if (fill) ctx.lineTo(x, y);
                else ctx.moveTo(x, y);
            } else {
                const prevX = xAt(i - 1);
                const prevY = yAt(i - 1);
                ctx.quadraticCurveTo(prevX, prevY, (prevX + x) / 2, (prevY + y) / 2);
                if (i === count - 1) ctx.lineTo(x, y);
            }
        }
    },

    _drawSmoothArea(ctx, count, xAt, yAt, color, padding, chartHeight, endX) {
        ctx.beginPath();
        ctx.moveTo(padding.left, padding.top + chartHeight);
        this._traceSmoothCurve(ctx, count, xAt, yAt, true);
        ctx.lineTo(endX, padding.top + chartHeight);
        ctx.closePath();

        const gradient = ctx.createLinearGradient(0, padding.top, 0, padding.top + chartHeight);
        gradient.addColorStop(0, color + '40');
        gradient.addColorStop(1, color + '05');
        ctx.fillStyle = gradient;
        ctx.fill();

        ctx.beginPath();
        this._traceSmoothCurve(ctx, count, xAt, yAt, false);
        ctx.strokeStyle = color;
        ctx.lineWidth = 2;
        ctx.lineCap = 'round';
        ctx.lineJoin = 'round';
        ctx.stroke();
    },

    drawLine(ctx, data, color, padding, chartWidth, chartHeight) {
        if (!data || data.length === 0) return;

        const points = data.length;
        const stepX = chartWidth / (points - 1);

        const xAt = i => padding.left + i * stepX;
        const yAt = i => padding.top + chartHeight - (data[i] / 100 * chartHeight);
        this._drawSmoothArea(ctx, points, xAt, yAt, color, padding, chartHeight, padding.left + chartWidth);

        // Draw current value dot
        const lastX = padding.left + chartWidth;
        const lastY = padding.top + chartHeight - (data[data.length - 1] / 100 * chartHeight);

        ctx.beginPath();
        ctx.arc(lastX, lastY, 4, 0, Math.PI * 2);
        ctx.fillStyle = color;
        ctx.fill();

        // Glow effect
        ctx.beginPath();
        ctx.arc(lastX, lastY, 6, 0, Math.PI * 2);
        ctx.fillStyle = color + '40';
        ctx.fill();
    },
    
    // ==================== DATA USAGE METHODS ====================

    /** Human-readable bytes (base-1024): 1536 -> "1.5 KB" ("1,5 Ko" in French). */
    formatBytes(bytes) {
        if (bytes == null || isNaN(bytes) || bytes <= 0) return this._sizeText('B', '0');
        var units = ['B', 'KB', 'MB', 'GB', 'TB'];
        var i = Math.floor(Math.log(bytes) / Math.log(1024));
        if (i >= units.length) i = units.length - 1;
        var val = bytes / Math.pow(1024, i);
        var d = val >= 100 || i === 0 ? 0 : 1;
        return this._sizeText(units[i], this._localNum(val, d, d));
    },

    /** Number in the app language ("1,5" in French), without grouping. */
    _localNum(val, minDecimals, maxDecimals) {
        try {
            return val.toLocaleString(BYD.i18n.getLang(), {
                minimumFractionDigits: minDecimals, maximumFractionDigits: maxDecimals, useGrouping: false });
        } catch (e) {
            return val.toFixed(maxDecimals);
        }
    },

    /** "{n} MB" from the storage.unit_* keys ("Mo" in French), English when the key is missing. */
    _sizeText(unit, n) {
        var key = 'storage.unit_' + unit.toLowerCase();
        var v = BYD.i18n.t(key, { n: n });
        return v && v !== key ? v : n + ' ' + unit;
    },

    /** App memory value in MB, one decimal at most; "--" when missing. */
    _mbText(mb) {
        return this._sizeText('MB', typeof mb === 'number' && !isNaN(mb) ? this._localNum(mb, 0, 1) : '--');
    },

    /** Day label from the daemon's yyyy-MM-dd day key, in the app language. */
    _dataUsageDay(key, options) {
        var m = /^(\d{4})-(\d{2})-(\d{2})$/.exec(key || '');
        if (!m) return key || '';
        try {
            return new Date(Date.UTC(+m[1], m[2] - 1, +m[3], 12)).toLocaleDateString(BYD.i18n.getLang(), options);
        } catch (e) {
            return key;
        }
    },

    setDataUsageRange(days) {
        this.dataUsageRange = days;
        var sel = document.getElementById('dataUsageTimeSelector');
        if (sel) {
            sel.querySelectorAll('.time-btn').forEach(function (btn) {
                btn.classList.toggle('active', parseInt(btn.dataset.days) === days);
            });
        }
        this.fetchDataUsage();
    },

    /** Fetch usage + reflect the enabled/disabled state into the card UI.
     *  Every exit path of the latest request calls applyDataUsageState() so the
     *  card can never sit blank: on a non-2xx status, a JSON-parse throw, or a rejected
     *  fetch we fall back to painting the current (default-or-last-known) state
     *  — the hint at minimum — instead of returning early and leaving both the
     *  hint and content divs at their HTML display:none. Superseded requests
     *  must not repaint a newer range or refresh. */
    async fetchDataUsage() {
        var generation = ++this._dataUsageRequestGeneration;
        try {
            var res = await fetch('/api/performance/data-usage?days=' + this.dataUsageRange);
            if (generation !== this._dataUsageRequestGeneration) return;
            if (!res.ok) { this.applyDataUsageState(); return; }
            var data = await res.json();
            if (generation !== this._dataUsageRequestGeneration) return;
            this.dataUsageData = data || { days: [], enabled: false, available: true };
            this.applyDataUsageState();
            this.updateDataUsageStats();
            this.renderDataUsageChart();
        } catch (e) {
            if (generation !== this._dataUsageRequestGeneration) return;
            console.error('[Performance] data-usage fetch error:', e);
            try { this.applyDataUsageState(); } catch (e2) {}
        }
    },

    /** Show the toggle position + swap hint/content based on enabled flag. */
    applyDataUsageState() {
        var enabled = !!this.dataUsageData.enabled;
        var cb = document.getElementById('dataUsageEnabled');
        if (cb) cb.checked = enabled;
        var hint = document.getElementById('dataUsageHint');
        var content = document.getElementById('dataUsageContent');
        if (hint) hint.style.display = enabled ? 'none' : 'block';
        if (content) content.style.display = enabled ? 'block' : 'none';

        // Note line: "collecting…" until the first day lands, or a kernel-
        // unsupported message if qtaguid is unreadable.
        var note = document.getElementById('dataUsageNote');
        if (note) {
            if (enabled && this.dataUsageData.available === false) {
                note.textContent = BYD.i18n.t('performance.data_usage_unavailable');
                note.style.display = 'block';
            } else if (enabled && (!this.dataUsageData.days || this.dataUsageData.days.length === 0)) {
                note.textContent = BYD.i18n.t('performance.data_usage_collecting');
                note.style.display = 'block';
            } else {
                note.style.display = 'none';
            }
        }
    },

    /** Toggle handler wired to the checkbox onchange. */
    async toggleDataUsage(enabled) {
        try {
            // Optimistic UI swap; fetchDataUsage below reconciles with the server.
            this.dataUsageData.enabled = enabled;
            this.applyDataUsageState();
            await fetch('/api/performance/data-usage/toggle', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ enabled: enabled })
            });
        } catch (e) {
            console.error('[Performance] data-usage toggle error:', e);
        } finally {
            // Re-pull the authoritative state (also refreshes chart when enabling).
            this.fetchDataUsage();
        }
    },

    updateDataUsageStats() {
        var d = this.dataUsageData || {};
        this.updateElement('duTotal', this.formatBytes(d.total));
        this.updateElement('duWifi', this.formatBytes(d.totalWifi));
        this.updateElement('duMobile', this.formatBytes(d.totalMobile));
        this.updateElement('duApp', this.formatBytes(d.totalApp));
        this.updateElement('duSystem', this.formatBytes(d.totalSystem));
    },

    /**
     * Stacked daily bar chart: WiFi (brand-secondary) stacked on Mobile
     * (chart-warning). One bar per day over the selected range; missing days
     * render as gaps (zero-height). Uses the same canvas/DPR setup as the SOC
     * chart via createChart.
     */
    renderDataUsageChart() {
        // The Data tab starts hidden (display:none), so the canvas is 0×0 when
        // initCharts() first runs — the chart object cached at boot has width=0
        // and drawing into it paints nothing (the "data comes but no chart" bug).
        // Mirror renderVoltageChart/renderThermalChart: if the canvas isn't laid
        // out yet, defer via the IntersectionObserver; once visible, RECREATE the
        // chart so it picks up the real dimensions before drawing.
        var canvas = document.getElementById('dataUsageChart');
        if (!canvas) return;
        var r = canvas.getBoundingClientRect();
        if (r.width === 0 || r.height === 0) {
            this._scheduleVisibilityRender('dataUsageChart', 'dataUsage');
            return;
        }
        this.charts.dataUsage = this.createChart('dataUsageChart', 'dataUsage');
        var chart = this.charts.dataUsage;
        if (!chart || !chart.ctx) return;
        var ctx = chart.ctx, width = chart.width, height = chart.height;
        var padding = { top: 15, right: 15, bottom: 30, left: 55 };
        var chartWidth = width - padding.left - padding.right;
        var chartHeight = height - padding.top - padding.bottom;

        ctx.clearRect(0, 0, width, height);

        var days = (this.dataUsageData && this.dataUsageData.days) || [];
        if (!days.length) {
            ctx.fillStyle = this.colors.text;
            ctx.font = '13px Inter, sans-serif';
            ctx.textAlign = 'center';
            ctx.fillText(BYD.i18n.t('performance.data_usage_no_data'), width / 2, height / 2);
            return;
        }

        // Peak daily total for the Y scale (min 1 MB so tiny values still show).
        var maxTotal = 1024 * 1024;
        days.forEach(function (d) { if (d.total > maxTotal) maxTotal = d.total; });

        var wifiColor = (getComputedStyle(document.documentElement)
            .getPropertyValue('--brand-secondary') || '#0EA5E9').trim();
        var mobileColor = (getComputedStyle(document.documentElement)
            .getPropertyValue('--chart-warning') || '#f59e0b').trim();

        // Grid + Y labels (4 rows).
        ctx.strokeStyle = this.colors.grid;
        ctx.lineWidth = 1;
        ctx.textAlign = 'right';
        ctx.font = '10px Inter, sans-serif';
        for (var i = 0; i <= 4; i++) {
            var y = padding.top + (chartHeight * i / 4);
            ctx.beginPath();
            ctx.moveTo(padding.left, y);
            ctx.lineTo(width - padding.right, y);
            ctx.stroke();
            ctx.fillStyle = this.colors.text;
            ctx.fillText(this.formatBytes(maxTotal * (4 - i) / 4), padding.left - 8, y + 3);
        }

        // Bars.
        var n = days.length;
        var slot = chartWidth / n;
        var barW = Math.max(2, Math.min(slot * 0.7, 28));
        var self = this;
        days.forEach(function (d, idx) {
            var cx = padding.left + slot * idx + slot / 2;
            var x = cx - barW / 2;
            var wifiH = (d.wifi / maxTotal) * chartHeight;
            var mobileH = (d.mobile / maxTotal) * chartHeight;
            var otherH = (d.other / maxTotal) * chartHeight;
            var yBase = padding.top + chartHeight;
            // Mobile at the bottom, WiFi stacked above, other on top.
            ctx.fillStyle = mobileColor;
            ctx.fillRect(x, yBase - mobileH, barW, mobileH);
            ctx.fillStyle = wifiColor;
            ctx.fillRect(x, yBase - mobileH - wifiH, barW, wifiH);
            if (otherH > 0) {
                ctx.fillStyle = self.colors.text;
                ctx.fillRect(x, yBase - mobileH - wifiH - otherH, barW, otherH);
            }
        });

        // X labels: first, middle, last day (avoid clutter over 30 bars).
        ctx.fillStyle = this.colors.text;
        ctx.textAlign = 'center';
        ctx.font = '10px Inter, sans-serif';
        var idxs = n <= 3 ? days.map(function (_, i) { return i; }) : [0, Math.floor(n / 2), n - 1];
        idxs.forEach(function (idx) {
            var cx = padding.left + slot * idx + slot / 2;
            var label = self._dataUsageDay(days[idx].date, { day: 'numeric', month: 'numeric', timeZone: 'UTC' });
            ctx.fillText(label, cx, height - 10);
        });

        // Hover tooltip: highlight the hovered day's bar slot + show a box with
        // that day's WiFi / Mobile / Total. Gated on this chart being hovered.
        if (this.tooltip && this.tooltip.visible && this.tooltip.chartId === 'dataUsage'
                && this.tooltip.dataIndex >= 0 && this.tooltip.dataIndex < n) {
            var hd = days[this.tooltip.dataIndex];
            var hcx = padding.left + slot * this.tooltip.dataIndex + slot / 2;
            // Faint highlight over the hovered slot.
            ctx.fillStyle = 'rgba(255,255,255,0.06)';
            ctx.fillRect(hcx - slot / 2, padding.top, slot, chartHeight);
            var lines = [
                this._dataUsageDay(hd.date, { weekday: 'short', day: 'numeric', month: 'short', timeZone: 'UTC' }),
                this._labelValue(BYD.i18n.t('performance.data_usage_total'), this.formatBytes(hd.total)),
                this._labelValue(BYD.i18n.t('performance.data_usage_wifi'), this.formatBytes(hd.wifi)),
                this._labelValue(BYD.i18n.t('performance.data_usage_mobile'), this.formatBytes(hd.mobile))
            ];
            if (hd.other > 0) lines.push(this._labelValue(BYD.i18n.t('performance.data_usage_other'), this.formatBytes(hd.other)));
            ctx.font = '11px Inter, sans-serif';
            var boxW = 0;
            lines.forEach(function (l) { boxW = Math.max(boxW, ctx.measureText(l).width); });
            boxW += 16;
            var lineH = 15, boxH = lines.length * lineH + 10;
            // Keep the box inside the canvas horizontally.
            var bx = Math.min(Math.max(hcx + 8, padding.left), width - padding.right - boxW);
            var by = padding.top + 6;
            ctx.fillStyle = (this.colors.tooltipBg || 'rgba(20,20,30,0.95)');
            ctx.strokeStyle = (this.colors.tooltipBorder || 'rgba(255,255,255,0.1)');
            ctx.lineWidth = 1;
            if (ctx.fillRect) { ctx.fillRect(bx, by, boxW, boxH); ctx.strokeRect(bx, by, boxW, boxH); }
            ctx.textAlign = 'left';
            ctx.fillStyle = (this.colors.tooltipText || '#FFFFFF');
            lines.forEach(function (l, i) {
                ctx.fillText(l, bx + 8, by + 16 + i * lineH);
            });
        }
    },

    // ==================== SOC CHART METHODS ====================

    /**
     * Set SOC time range and refresh data
     */
    setSocTimeRange(hours) {
        this.socTimeRange = hours;
        
        // Update button states — scoped to SOC chart only
        const selector = document.getElementById('socTimeSelector');
        if (selector) {
            selector.querySelectorAll('.time-btn').forEach(btn => {
                btn.classList.toggle('active', parseInt(btn.dataset.hours) === hours);
            });
        }
        
        // Fetch new data
        this.fetchSocHistory();
    },
    
    /**
     * Fetch SOC history from API
     */
    async fetchSocHistory() {
        // Only the latest range selection or refresh may update the chart and stale state.
        const generation = ++this._socRequestGeneration;
        try {
            const url = `/api/performance/soc/full?hours=${this.socTimeRange}&points=300`;
            const res = await fetch(url);
            if (generation !== this._socRequestGeneration) return;
            
            if (res.ok) {
                const data = await res.json();
                if (generation !== this._socRequestGeneration) return;
                this.socData = {
                    history: data.history || [],
                    stats: data.stats || {},
                    sessions: data.chargingSessions || [],
                    hasLiveData: data.hasLiveData || false
                };
                
                this.updateSocStats();
                this.renderSocChart();
                this.socFetchFailures = 0;
            } else {
                console.error('[Performance] SOC fetch failed:', res.status);
                this.noteSocFetchFailure();
            }
        } catch (e) {
            if (generation !== this._socRequestGeneration) return;
            console.error('[Performance] SOC fetch error:', e);
            this.noteSocFetchFailure();
        }
    },

    /**
     * A failed poll leaves the previous chart frame on screen, which is indistinguishable from a
     * frozen graph. Rather than blank a still-useful chart on one transport blip, mark the readouts
     * stale only after several consecutive failures, and let a success clear it.
     */
    socFetchFailures: 0,
    SOC_STALE_AFTER_FAILURES: 3,
    noteSocFetchFailure() {
        this.socFetchFailures = (this.socFetchFailures || 0) + 1;
        if (this.socFetchFailures === this.SOC_STALE_AFTER_FAILURES) {
            // Suffix the current readout rather than wiping it: the last known value is still the
            // best information available, it just should not look live.
            //
            // BOTH readouts, because the page carries two SOC layouts — the stats card writes
            // #socCurrent (updateSocStats) and the EV dashboard writes #evSocValue. Marking only
            // the first left the cue invisible on whichever layout was showing the other, which
            // defeats the point of the marker.
            ['socCurrent', 'evSocValue'].forEach(function (id) {
                const el = document.getElementById(id);
                if (el && el.textContent && el.textContent.indexOf('\u2022') === -1) {
                    el.textContent = el.textContent + ' \u2022 '
                        + ((BYD.i18n && BYD.i18n.t && BYD.i18n.t('performance.soc_stale_suffix')) || 'stale');
                }
            });
        }
    },
    
    /**
     * Update SOC statistics display
     */
    updateSocStats() {
        const stats = this.socData.stats;
        
        // Current SOC - try from stats first, then from live data
        let current = stats.currentSoc;
        if (current == null && this.socData.history && this.socData.history.length > 0) {
            current = this.socData.history[this.socData.history.length - 1].soc;
        }
        this.updateElement('socCurrent', current != null ? current.toFixed(0) + '%' : '--%');
        
        // Current kWh - from latest history point
        let currentKwh = null;
        let currentRange = null;
        let isCharging = false;
        if (this.socData.history && this.socData.history.length > 0) {
            const latest = this.socData.history[this.socData.history.length - 1];
            if (latest.kwh && latest.kwh > 0) {
                currentKwh = latest.kwh;
            }
            if (latest.range && latest.range > 0) {
                currentRange = latest.range;
            }
            isCharging = latest.charging;
        }
        this.updateElement('socKwh', currentKwh != null ? this._localNum(currentKwh, 1, 1) + ' kWh' : '-- kWh');
        
        // Min/Max/Avg
        this.updateElement('socMin', stats.minSoc != null ? stats.minSoc.toFixed(0) + '%' : '--%');
        this.updateElement('socMax', stats.maxSoc != null ? stats.maxSoc.toFixed(0) + '%' : '--%');
        this.updateElement('socAvg', stats.avgSoc != null ? stats.avgSoc.toFixed(0) + '%' : '--%');
        
        // Charging sessions
        this.updateElement('chargingSessions', stats.chargingSessions != null ? stats.chargingSessions : '--');
        
        // Update EV Battery Card
        this.updateElement('evSocValue', current != null ? current.toFixed(0) : '--');
        this.updateElement('evKwhValue', currentKwh != null ? this._localNum(currentKwh, 1, 1) : '--');
        this.updateElement('evRangeValue', currentRange != null ? BYD.units.dist(currentRange) : '-- ' + BYD.units.distLabel());
        this.updateElement('evChargingStatus', isCharging ? BYD.i18n.t('performance.status_charging') : BYD.i18n.t('performance.status_idle'));
        const evChargingStatus = document.getElementById('evChargingStatus');
        if (evChargingStatus) evChargingStatus.classList.toggle('is-charging', !!isCharging);
        
        // Update EV SOC bar
        const evSocBar = document.getElementById('evSocBar');
        if (evSocBar && current != null) {
            evSocBar.style.width = Math.min(100, Math.max(0, current)) + '%';
        }
        
        // Update EV Battery card status color
        const evCard = document.getElementById('evBatteryCard');
        if (evCard && current != null) {
            evCard.classList.remove('warning', 'danger');
            if (current < 15) evCard.classList.add('danger');
            else if (current < 30) evCard.classList.add('warning');
        }
        
        // SOH from latest history point (fallback when battery health API hasn't loaded yet)
        if (this.socData.history && this.socData.history.length > 0) {
            const latest = this.socData.history[this.socData.history.length - 1];
            if (latest.soh && latest.soh > 0) {
                const sohEl = document.getElementById('evSohValue');
                if (sohEl && sohEl.textContent === '--%') {
                    sohEl.textContent = this._localNum(latest.soh, 1, 1) + '%';
                }
                // Also update battery health card if not yet populated
                const sohValEl = document.getElementById('sohValue');
                if (sohValEl && sohValEl.textContent === '--%') {
                    sohValEl.textContent = this._localNum(latest.soh, 1, 1) + '%';
                }
                const badge = document.getElementById('sohBadge');
                if (badge && badge.style.display === 'none') {
                    badge.style.display = '';
                    badge.textContent = BYD.i18n.t('performance.soh_badge', {pct: latest.soh.toFixed(0)});
                    if (latest.soh >= 90) badge.className = 'gpu-status-badge efficient';
                    else if (latest.soh >= 80) badge.className = 'gpu-status-badge optimal';
                    else if (latest.soh >= 70) badge.className = 'gpu-status-badge heavy';
                    else badge.className = 'gpu-status-badge critical';
                }
            }
        }
    },
    
    updateElement(id, value) {
        const el = document.getElementById(id);
        if (el) el.textContent = value;
    },
    
    /**
     * Render SOC chart with charging indicators
     */
    renderSocChart() {
        const chart = this.charts.soc;
        if (!chart || !chart.ctx) return;
        
        const { ctx, width, height } = chart;
        const padding = { top: 15, right: 15, bottom: 30, left: 45 };
        const chartWidth = width - padding.left - padding.right;
        const chartHeight = height - padding.top - padding.bottom;
        
        const history = this.socData.history;
        
        // Clear canvas
        ctx.clearRect(0, 0, width, height);
        
        if (!history || history.length === 0) {
            // Draw empty state
            ctx.fillStyle = this.colors.text;
            ctx.font = '14px Inter, sans-serif';
            ctx.textAlign = 'center';
            ctx.fillText(BYD.i18n.t('performance.soc_no_data'), width / 2, height / 2 - 10);
            ctx.font = '12px Inter, sans-serif';
            ctx.fillText(BYD.i18n.t('performance.soc_will_appear'), width / 2, height / 2 + 15);
            return;
        }

        // If only one point, show current value prominently
        if (history.length === 1) {
            const soc = history[0].soc;
            ctx.fillStyle = this.colors.soc;
            ctx.font = 'bold 48px JetBrains Mono, monospace';
            ctx.textAlign = 'center';
            ctx.fillText(soc.toFixed(0) + '%', width / 2, height / 2);
            ctx.fillStyle = this.colors.text;
            ctx.font = '12px Inter, sans-serif';
            ctx.fillText(BYD.i18n.t('performance.soc_current_label'), width / 2, height / 2 + 30);
            ctx.fillText(BYD.i18n.t('performance.soc_history_will_build'), width / 2, height / 2 + 50);
            return;
        }
        
        // Find min/max for Y axis (SOC is 0-100%)
        const minSoc = 0;
        const maxSoc = 100;
        
        // Time range
        const timeStart = history[0].t;
        const timeEnd = history[history.length - 1].t;
        // Defence-in-depth: every x is (t - timeStart) / timeRange, so a non-ascending series
        // (possible only if a clock correction slipped past the backend's upper time bound and
        // monotonicity guard) would divide by <= 0 and produce Infinity/NaN coordinates — a blank
        // or garbage line that reads as a frozen graph. Fall back to 1 so the chart degenerates to
        // a readable flat/left-anchored line instead of vanishing.
        const rawRange = timeEnd - timeStart;
        const timeRange = rawRange > 0 ? rawRange : 1;
        
        this.drawPercentageGrid(ctx, padding, width, chartHeight);
        
        // X-axis time labels
        ctx.textAlign = 'center';
        const timeLabels = this.getTimeLabels(timeStart, timeEnd, this.socTimeRange);
        timeLabels.forEach(label => {
            const x = padding.left + ((label.time - timeStart) / timeRange) * chartWidth;
            ctx.fillText(label.text, x, height - 8);
        });
        
        // Draw charging regions first (background)
        this.drawChargingRegions(ctx, history, padding, chartWidth, chartHeight, timeStart, timeRange);
        
        // Draw SOC line
        this.drawSocLine(ctx, history, padding, chartWidth, chartHeight, timeStart, timeRange, minSoc, maxSoc, width);
    },
    
    /**
     * Draw SOC line with gradient fill
     */
    drawSocLine(ctx, history, padding, chartWidth, chartHeight, timeStart, timeRange, minSoc, maxSoc, width) {
        if (history.length < 2) return;
        
        const socRange = maxSoc - minSoc;
        
        const xAt = i => padding.left + ((history[i].t - timeStart) / timeRange) * chartWidth;
        const yAt = i => padding.top + chartHeight - ((history[i].soc - minSoc) / socRange * chartHeight);
        const lastPoint = history[history.length - 1];
        const lastX = xAt(history.length - 1);
        this._drawSmoothArea(ctx, history.length, xAt, yAt, this.colors.soc, padding, chartHeight, lastX);

        // Draw current value dot
        const lastY = padding.top + chartHeight - ((lastPoint.soc - minSoc) / socRange * chartHeight);
        
        ctx.beginPath();
        ctx.arc(lastX, lastY, 5, 0, Math.PI * 2);
        ctx.fillStyle = this.colors.soc;
        ctx.fill();
        
        // Glow
        ctx.beginPath();
        ctx.arc(lastX, lastY, 8, 0, Math.PI * 2);
        ctx.fillStyle = this.colors.soc + '40';
        ctx.fill();
        
        // SOTA: Current value label with smart positioning to stay in bounds
        const labelText = lastPoint.soc.toFixed(0) + '%';
        ctx.font = 'bold 11px JetBrains Mono, monospace';
        const textWidth = ctx.measureText(labelText).width;
        
        // Calculate label position - keep within chart bounds
        let labelX = lastX + 12;
        let labelY = lastY + 4;
        
        // If label would overflow right edge, position to the left
        if (labelX + textWidth > width - padding.right) {
            labelX = lastX - textWidth - 12;
        }
        
        // If label would overflow top, position below the point
        if (labelY - 10 < padding.top) {
            labelY = lastY + 20;
        }
        
        // If label would overflow bottom, position above the point
        if (labelY > padding.top + chartHeight - 5) {
            labelY = lastY - 10;
        }
        
        // Draw label background for better readability
        const bgPadding = 4;
        ctx.fillStyle = this.colors.tooltipBg;
        ctx.fillRect(labelX - bgPadding, labelY - 12, textWidth + bgPadding * 2, 16);

        ctx.fillStyle = this.colors.tooltipText;
        ctx.textAlign = 'left';
        ctx.fillText(labelText, labelX, labelY);
        
        // SOTA: Draw interactive crosshair and tooltip if hovering SOC chart
        if (this.tooltip.visible && this.tooltip.chartId === 'soc') {
            this.drawSocCrosshairAndTooltip(ctx, history, padding, chartWidth, chartHeight, timeStart, timeRange, minSoc, socRange, width);
        }
    },
    
    /**
     * SOTA: Draw crosshair and tooltip for SOC chart
     */
    drawSocCrosshairAndTooltip(ctx, history, padding, chartWidth, chartHeight, timeStart, timeRange, minSoc, socRange, width) {
        const dataIndex = this.tooltip.dataIndex;
        if (dataIndex < 0 || dataIndex >= history.length) return;
        
        const point = history[dataIndex];
        const x = padding.left + ((point.t - timeStart) / timeRange) * chartWidth;
        const y = padding.top + chartHeight - ((point.soc - minSoc) / socRange * chartHeight);
        
        // Draw vertical crosshair line
        this._drawVerticalCrosshair(ctx, x, padding.top, chartHeight);
        
        this._drawHoverPoint(ctx, x, y, this.colors.soc, 7);

        // Format time
        const timeLabel = this._historyTimeLabel(point.t);
        
        // Draw tooltip
        this.drawSocTooltipBox(ctx, x, y, point, timeLabel, width, padding);
    },
    
    /**
     * Draw SOC tooltip box with detailed info
     */
    drawSocTooltipBox(ctx, x, y, point, timeLabel, canvasWidth, padding) {
        const boxPadding = 10;
        const lineHeight = 16;
        const boxWidth = 130;
        // Add extra line for kWh if available
        const hasKwh = point.kwh && point.kwh > 0;
        const boxHeight = boxPadding * 2 + lineHeight * (hasKwh ? 5 : 4);
        
        // Position tooltip to avoid overflow
        let tooltipX = x + 15;
        let tooltipY = Math.max(padding.top + 10, y - boxHeight / 2);
        
        // Keep within horizontal bounds
        if (tooltipX + boxWidth > canvasWidth - padding.right) {
            tooltipX = x - boxWidth - 15;
        }
        
        // Keep within vertical bounds
        if (tooltipY + boxHeight > padding.top + (canvasWidth * 0.6)) {
            tooltipY = padding.top + 10;
        }
        
        this._drawTooltipBackground(ctx, tooltipX, tooltipY, boxWidth, boxHeight);
        
        // Draw date/time
        this._drawTooltipHeading(ctx, timeLabel, tooltipX + boxPadding, tooltipY + boxPadding + 10);
        
        // SOC value
        ctx.fillStyle = this.colors.soc;
        ctx.font = 'bold 16px JetBrains Mono, monospace';
        ctx.fillText(this._localNum(point.soc, 1, 1) + '%', tooltipX + boxPadding, tooltipY + boxPadding + 30);
        
        // kWh remaining (if available)
        let yOffset = 48;
        if (hasKwh) {
            ctx.fillStyle = '#fbbf24'; // Amber color for energy
            ctx.font = '11px Inter, sans-serif';
            // Bolt glyph drawn as a path (canvas text can't carry the SVG icon set).
            const bx = tooltipX + boxPadding, by = tooltipY + boxPadding + yOffset - 9;
            ctx.beginPath();
            ctx.moveTo(bx + 6, by);
            ctx.lineTo(bx + 1, by + 6);
            ctx.lineTo(bx + 4.5, by + 6);
            ctx.lineTo(bx + 3.5, by + 10);
            ctx.lineTo(bx + 8.5, by + 4);
            ctx.lineTo(bx + 5, by + 4);
            ctx.closePath();
            ctx.fill();
            ctx.fillText(this._localNum(point.kwh, 1, 1) + ' kWh', bx + 12, tooltipY + boxPadding + yOffset);
            yOffset += 16;
        }
        
        // Charging status
        ctx.fillStyle = point.charging ? this.colors.charging : this.colors.text;
        ctx.font = '11px Inter, sans-serif';
        ctx.fillText(point.charging ? BYD.i18n.t('performance.status_charging') : BYD.i18n.t('performance.status_not_charging'), tooltipX + boxPadding, tooltipY + boxPadding + yOffset);
        yOffset += 16;

        // Range if available
        if (point.range && point.range > 0) {
            ctx.fillStyle = this.colors.tooltipText;
            ctx.fillText(BYD.i18n.t('performance.tooltip_range_km', {km: point.range.toFixed(0)}), tooltipX + boxPadding, tooltipY + boxPadding + yOffset);
        }
    },
    
    /**
     * Generate time labels for X axis
     */
    getTimeLabels(startTime, endTime, hoursRange) {
        const labels = [];
        const range = endTime - startTime;
        
        // Determine label interval based on range
        let labelCount = 5;
        if (hoursRange <= 24) labelCount = 6;
        else if (hoursRange <= 72) labelCount = 4;
        else labelCount = 7;
        
        for (let i = 0; i <= labelCount; i++) {
            const time = startTime + (range * i / labelCount);
            const date = new Date(time);
            
            let text;
            if (hoursRange <= 24) {
                // Show hours
                text = date.getHours().toString().padStart(2, '0') + ':00';
            } else {
                // Show day/month
                text = date.toLocaleDateString(BYD.i18n.getLang(), { day: 'numeric', month: 'numeric' });
            }
            
            labels.push({ time, text });
        }
        
        return labels;
    },

    // ==================== BATTERY HEALTH ====================

    batteryTimeRange: 72,
    healthTimeRange: 72,
    batteryHealthData: null,

    setBatteryTimeRange(hours) {
        this.batteryTimeRange = hours;
        
        // Update button states — scoped to voltage chart only
        const selector = document.getElementById('voltageTimeSelector');
        if (selector) {
            selector.querySelectorAll('.time-btn').forEach(btn => {
                btn.classList.toggle('active', parseInt(btn.dataset.hours) === hours);
            });
        }
        
        this.fetchBatteryHealth();
    },

    setHealthTimeRange(hours) {
        this.healthTimeRange = hours;
        
        // Update button states — scoped to health chart only
        const selector = document.getElementById('healthTimeSelector');
        if (selector) {
            selector.querySelectorAll('.time-btn').forEach(btn => {
                btn.classList.toggle('active', parseInt(btn.dataset.hours) === hours);
            });
        }
        
        this.fetchBatteryHealth();
    },

    async fetchBatteryHealth() {
        try {
            const hours = Math.max(this.batteryTimeRange, this.healthTimeRange);
            const res = await fetch(`/api/performance/battery?hours=${hours}&points=300`);
            if (!res.ok) return;
            
            this.batteryHealthData = await res.json();
            this.updateBatteryHealthUI();
            this.renderVoltageChart();
            this.renderThermalChart();
        } catch (e) {
            console.error('[Performance] Battery health fetch error:', e);
        }
        // A report already in flight may finish after a tab change. Do not
        // start its follow-up request for a card that is no longer visible.
        if (this._shouldRunBatteryReports() && this.batteryHealthPollInterval) {
            this.fetchHvCells();
        }
    },

    // Live cell readings; the card stays hidden until the car reports cell voltages.
    async fetchHvCells() {
        try {
            const res = await fetch('/api/performance/hv-cells', { cache: 'no-store' });
            if (!res.ok) return;
            this.renderHvCells(await res.json());
        } catch (e) {
            // Keep the last values; the next refresh tries again.
        }
    },

    renderHvCells(d) {
        const card = document.getElementById('hvCellsCard');
        if (!card) return;
        const num = (v) => (typeof v === 'number' && isFinite(v)) ? v : null;
        const lo = num(d && d.cellVoltMin), hi = num(d && d.cellVoltMax);
        const pack = num(d && d.packVolt), temp = num(d && d.tempAvg);
        const cells = lo !== null && hi !== null && hi >= lo;
        card.style.display = (cells || pack !== null) ? '' : 'none';
        this.updateElement('hvCellSpread', cells ? String(Math.round((hi - lo) * 1000)) : '--');
        this.updateElement('hvCellMin', lo !== null ? this._localNum(lo, 3, 3) + ' V' : '--');
        this.updateElement('hvCellMax', hi !== null ? this._localNum(hi, 3, 3) + ' V' : '--');
        this.updateElement('hvPackVolt', pack !== null ? Math.round(pack) + ' V' : '--');
        this.updateElement('hvCellTemp', temp !== null ? this._localNum(temp, 1, 1) + '°C' : '--');
    },

    updateBatteryHealthUI() {
        const d = this.batteryHealthData;
        if (!d) return;

        const c = d.current || {};
        const vs = d.voltageStats || {};

        // 12V stats
        this.updateElement('volt12vCurrent', c.voltage12v ? this._localNum(c.voltage12v, 2, 2) + 'V' : '--V');
        this.updateElement('volt12vMin', vs.min ? this._localNum(vs.min, 2, 2) + 'V' : '--V');
        this.updateElement('volt12vMax', vs.max ? this._localNum(vs.max, 2, 2) + 'V' : '--V');
        this.updateElement('volt12vAvg', vs.avg ? this._localNum(vs.avg, 2, 2) + 'V' : '--V');

        // SOH
        const soh = c.soh;
        this.updateElement('sohValue', soh != null ? this._localNum(soh, 1, 1) + '%' : '--%');
        this.updateElement('evSohValue', soh != null ? this._localNum(soh, 1, 1) + '%' : '--%');
        this.updateElement('estCapacity', c.estimatedCapacityKwh ? this._localNum(c.estimatedCapacityKwh, 1, 1) + ' kWh' : '-- kWh');

        // SOH badge
        const badge = document.getElementById('sohBadge');
        if (badge && soh != null) {
            badge.style.display = '';
            badge.textContent = BYD.i18n.t('performance.soh_badge', {pct: soh.toFixed(0)});
            if (soh >= 90) { badge.className = 'gpu-status-badge efficient'; }
            else if (soh >= 80) { badge.className = 'gpu-status-badge optimal'; }
            else if (soh >= 70) { badge.className = 'gpu-status-badge heavy'; }
            else { badge.className = 'gpu-status-badge critical'; }
        }

        // Thermal
        this.updateElement('tempHighVal', c.tempHigh != null ? this._localNum(c.tempHigh, 1, 1) + '°C' : '--°C');
        this.updateElement('tempLowVal', c.tempLow != null ? this._localNum(c.tempLow, 1, 1) + '°C' : '--°C');
        this.updateElement('tempDeltaVal', c.tempDelta != null ? this._localNum(c.tempDelta, 1, 1) + '°C' : '--°C');
        
        const status = c.thermalStatus || '--';
        const statusEl = document.getElementById('thermalStatus');
        if (statusEl) {
            // thermalStatus is a code: translate it for display only.
            const statusKey = {
                NORMAL: 'performance.thermal_normal',
                WARNING: 'performance.thermal_warning',
                CRITICAL: 'performance.thermal_critical'
            }[status];
            statusEl.textContent = statusKey ? BYD.i18n.t(statusKey) : status;
            statusEl.style.color = status === 'CRITICAL' ? 'var(--danger)' : status === 'WARNING' ? 'var(--warning)' : status === 'NORMAL' ? 'var(--success)' : 'var(--text-muted)';
        }
    },

    _prepareBatteryChart(type) {
        const id = type + 'Chart';
        const canvas = document.getElementById(id);
        if (!canvas) return null;
        const rect = canvas.getBoundingClientRect();
        if (rect.width === 0 || rect.height === 0) {
            this._scheduleVisibilityRender(id, type);
            return null;
        }
        const chart = this.charts[type] = this.createChart(id, type);
        if (!chart) return null;
        chart.ctx.clearRect(0, 0, chart.width, chart.height);
        return chart;
    },

    _drawBatteryGrid(ctx, padding, width, height, min, range, first, max, step, format) {
        ctx.strokeStyle = this.colors.grid;
        ctx.lineWidth = 1;
        for (let value = first; value <= max; value += step) {
            const y = padding.top + height - ((value - min) / range) * height;
            ctx.beginPath(); ctx.moveTo(padding.left, y); ctx.lineTo(width - padding.right, y); ctx.stroke();
            ctx.fillStyle = this.colors.text;
            ctx.font = '11px Inter';
            ctx.textAlign = 'right';
            ctx.fillText(format(value), padding.left - 6, y + 4);
        }
    },

    _drawBatteryTimeLabels(ctx, padding, chartWidth, height, timeStart, timeEnd, timeRange, hours) {
        const labels = this.getTimeLabels(timeStart, timeEnd, hours);
        ctx.fillStyle = this.colors.text;
        ctx.font = '11px Inter';
        ctx.textAlign = 'center';
        labels.forEach(label => {
            const x = padding.left + ((label.time - timeStart) / timeRange) * chartWidth;
            ctx.fillText(label.text, x, height - 6);
        });
    },

    _batteryChartData(type) {
        const d = this.batteryHealthData;
        return type === 'voltage'
            ? { history: (d && d.voltageHistory) || [], hours: this.batteryTimeRange }
            : { history: (d && d.thermalHistory) || [], hours: this.healthTimeRange };
    },

    _filterBatteryHistory(history, hours) {
        const cutoff = Date.now() - hours * 3600 * 1000;
        return history.filter(p => p.t >= cutoff);
    },

    _batteryChartPadding() {
        return { top: 20, right: 20, bottom: 30, left: 50 };
    },

    _batterySeries(type) {
        return type === 'voltage' ? [{ key: 'voltage', color: '#fbbf24' }] : [
            { key: 'high', color: '#ef4444', label: 'performance.tooltip_temp_hi' },
            { key: 'low', color: '#22c55e', label: 'performance.tooltip_temp_lo' },
            { key: 'avg', color: '#3b82f6', label: 'performance.tooltip_temp_avg' }
        ];
    },

    renderVoltageChart() {
        this._renderBatteryChart('voltage');
    },

    renderThermalChart() {
        this._renderBatteryChart('thermal');
    },

    _renderBatteryChart(type) {
        const { history: rawHistory, hours } = this._batteryChartData(type);
        if (rawHistory.length < 2) return;
        const chart = this._prepareBatteryChart(type);
        if (!chart) return;
        const { ctx, width: W, height: H } = chart;
        const history = this._filterBatteryHistory(rawHistory, hours);
        if (history.length < 2) return;
        const voltage = type === 'voltage';
        const padding = this._batteryChartPadding();
        const cW = W - padding.left - padding.right;
        const cH = H - padding.top - padding.bottom;
        const timeStart = history[0].t;
        const timeEnd = history[history.length - 1].t;
        // Guard equal or descending timestamps, as in the SOC chart.
        const rawTimeRange = timeEnd - timeStart;
        const timeRange = rawTimeRange > 0 ? rawTimeRange : 1;
        const series = this._batterySeries(type);

        let min = Infinity, max = -Infinity;
        history.forEach(p => {
            series.forEach(({ key }) => {
                const value = p[key];
                if (!voltage && value == null) return;
                if (value < min) min = value;
                if (value > max) max = value;
            });
        });
        const step = voltage ? 0.5 : 5;
        min = Math.floor(min / step) * step - step;
        max = Math.ceil(max / step) * step + step;
        if (voltage && min > 10.5) min = 10.5;
        const range = max - min || 1;
        const xAt = p => padding.left + ((p.t - timeStart) / timeRange) * cW;
        const yAt = value => padding.top + cH - ((value - min) / range) * cH;

        this._drawBatteryGrid(ctx, padding, W, cH, min, range,
            voltage ? Math.ceil(min) : Math.ceil(min / step) * step,
            max, step, voltage ? v => this._localNum(v, 1, 1) + 'V' : t => t + '°C');

        if (voltage) {
            const warnY = yAt(11.5);
            ctx.strokeStyle = 'rgba(239, 68, 68, 0.4)';
            ctx.setLineDash([4, 4]);
            ctx.beginPath(); ctx.moveTo(padding.left, warnY); ctx.lineTo(W - padding.right, warnY); ctx.stroke();
            ctx.setLineDash([]);
        }
        this.drawChargingRegions(ctx, history, padding, cW, cH, timeStart, timeRange);

        series.forEach(({ key, color }) => {
            ctx.strokeStyle = color;
            ctx.lineWidth = 2;
            ctx.beginPath();
            let started = false;
            history.forEach(p => {
                if (!voltage && p[key] == null) return;
                const x = xAt(p), y = yAt(p[key]);
                if (!started) { ctx.moveTo(x, y); started = true; } else { ctx.lineTo(x, y); }
            });
            ctx.stroke();
        });

        this._drawBatteryTimeLabels(ctx, padding, cW, H, timeStart, timeEnd, timeRange, hours);
        if (this.tooltip.visible && this.tooltip.chartId === type) {
            const idx = this.tooltip.dataIndex;
            if (idx < 0 || idx >= history.length) return;
            this._drawBatteryCrosshair(ctx, history[idx], padding, cH, W, xAt, yAt, series, voltage);
        }
    },

    _drawBatteryCrosshair(ctx, point, padding, cH, width, xAt, yAt, series, voltage) {
        const x = xAt(point);
        const visibleSeries = voltage ? series : series.filter(s => point[s.key] != null);
        this._drawVerticalCrosshair(ctx, x, padding.top, cH);
        visibleSeries.forEach(s => {
            this._drawHoverPoint(ctx, x, yAt(point[s.key]), s.color, voltage ? 7 : 5);
        });

        const timeLabel = this._historyTimeLabel(point.t);
        const boxPadding = 10;
        const lineHeight = 16;
        const boxWidth = voltage ? 130 : 140;
        const lines = (voltage ? 3 : 1 + visibleSeries.length) + (point.charging ? 1 : 0);
        const boxHeight = boxPadding * 2 + lineHeight * lines + (voltage ? 0 : 4);
        let tooltipX = x + 15;
        if (tooltipX + boxWidth > width - padding.right) tooltipX = x - boxWidth - 15;
        const tooltipY = voltage
            ? Math.max(padding.top + 10, yAt(point.voltage) - boxHeight / 2)
            : padding.top + 10;
        const textX = tooltipX + boxPadding, textY = tooltipY + boxPadding;

        this._drawTooltipBackground(ctx, tooltipX, tooltipY, boxWidth, boxHeight);
        this._drawTooltipHeading(ctx, timeLabel, textX, textY + 10);

        let yOff = voltage ? 48 : 28;
        if (voltage) {
            ctx.fillStyle = series[0].color;
            ctx.font = 'bold 16px JetBrains Mono, monospace';
            ctx.fillText(this._localNum(point.voltage, 2, 2) + 'V', textX, textY + 30);
        } else {
            visibleSeries.forEach(s => {
                ctx.fillStyle = s.color;
                ctx.font = '12px JetBrains Mono, monospace';
                ctx.fillText(BYD.i18n.t(s.label, {value: this._localNum(point[s.key], 1, 1)}), textX, textY + yOff);
                yOff += lineHeight;
            });
        }
        if (point.charging) {
            ctx.fillStyle = this.colors.charging || '#0ea5e9';
            ctx.font = '11px Inter, sans-serif';
            ctx.fillText(BYD.i18n.t('performance.status_charging'), textX, textY + yOff);
            yOff += lineHeight;
        }
        if (voltage) {
            ctx.fillStyle = point.voltage < 11.5 ? '#ef4444' : '#22c55e';
            ctx.font = '11px Inter, sans-serif';
            ctx.fillText(point.voltage < 11.5 ? BYD.i18n.t('performance.status_low_voltage') : BYD.i18n.t('performance.status_normal'), textX, textY + yOff);
        }
    },

    /**
     * Draw a rounded rectangle path (compatible with older WebViews that lack ctx.roundRect).
     */
    _drawRoundRect(ctx, x, y, w, h, r) {
        ctx.beginPath();
        ctx.moveTo(x + r, y);
        ctx.lineTo(x + w - r, y);
        ctx.quadraticCurveTo(x + w, y, x + w, y + r);
        ctx.lineTo(x + w, y + h - r);
        ctx.quadraticCurveTo(x + w, y + h, x + w - r, y + h);
        ctx.lineTo(x + r, y + h);
        ctx.quadraticCurveTo(x, y + h, x, y + h - r);
        ctx.lineTo(x, y + r);
        ctx.quadraticCurveTo(x, y, x + r, y);
        ctx.closePath();
    },

    /**
     * Draw charging regions as highlighted background areas on any chart.
     * Expects history points to have a `charging` boolean field.
     */
    drawChargingRegions(ctx, history, padding, chartWidth, chartHeight, timeStart, timeRange) {
        let inCharging = false;
        let startX = 0;

        history.forEach(p => {
            const x = padding.left + ((p.t - timeStart) / timeRange) * chartWidth;
            if (p.charging && !inCharging) {
                inCharging = true;
                startX = x;
            } else if (!p.charging && inCharging) {
                inCharging = false;
                ctx.fillStyle = 'rgba(14, 165, 233, 0.1)';
                ctx.fillRect(startX, padding.top, x - startX, chartHeight);
            }
        });

        if (inCharging) {
            ctx.fillStyle = 'rgba(14, 165, 233, 0.1)';
            ctx.fillRect(startX, padding.top, padding.left + chartWidth - startX, chartHeight);
        }
    },

    // ==================== SOH Detail Card ====================

    async fetchSohStatus() {
        try {
            const resp = await fetch('/api/performance/soh');
            const data = await resp.json();
            if (data.success) {
                this.updateSohDetailCard(data);
                if (this._sohFixPending && this._shouldRunBatteryReports()
                        && window.location.hash === '#soh-fix') {
                    this._sohFixPending = false;
                    this._scrollToSohFixBanner();
                }
            }
        } catch (e) {
            console.warn('[Performance] SOH fetch error:', e);
        }
    },

    updateSohDetailCard(data) {
        var setEl = function(id, val) { var el = document.getElementById(id); if (el) el.textContent = val; };

        // When no nominal is set, hide the SOH percentage entirely and prompt
        // the user to configure capacity. Without a nominal the formula has
        // nothing to divide by.
        var nominalSet = data.nominalCapacityKwh > 0;
        var displaySource = data.displaySource || (data.hasEstimate ? 'live' : 'unavailable');
        var displaySoh = (typeof data.displaySoh === 'number') ? data.displaySoh : -1;

        var percentEl = document.getElementById('sohDetailPercent');
        var fallbackEl = document.getElementById('sohFallbackCaption');

        var calSoh = (data.calibration && data.calibration.soh) ? data.calibration.soh : -1;
        var calTs = (data.calibration && data.calibration.timestampMs) ? data.calibration.timestampMs : 0;
        var calDateStr = '';
        if (calTs > 0) {
            calDateStr = new Date(calTs).toLocaleDateString(BYD.i18n.getLang(), { day: 'numeric', month: 'short', year: 'numeric' });
        }

        // The direct OEM health index is already a complete percentage and does not
        // require a configured nominal pack size. Calculated sources still do.
        if (!nominalSet && displaySource !== 'oem') {
            if (percentEl) {
                percentEl.style.display = '';
                percentEl.textContent = BYD.i18n.t('soh.set_battery_capacity_prompt') || '—';
            }
            if (fallbackEl) { fallbackEl.hidden = true; fallbackEl.textContent = ''; }
        } else if (displaySoh > 0 && displaySource !== 'unavailable') {
            // Any priority-chain source with a real value renders the same
            // way: show the percent. Sources include 'oem' (direct vehicle index),
            // 'frame_anchor' (peak-charge), 'capacity_ah' (BMS coulomb),
            // 'live' (derived formula), 'calibration' (charge-session anchor).
            // Source-specific captions handled below — calibration shows the
            // verified date, every other source hides the fallback caption.
            if (percentEl) {
                percentEl.style.display = '';
                percentEl.textContent = this._localNum(displaySoh, 1, 1) + '%';
            }
            if (fallbackEl) {
                if (displaySource === 'calibration') {
                    var capPct = this._localNum(calSoh > 0 ? calSoh : displaySoh, 1, 1);
                    fallbackEl.textContent = BYD.i18n.t('soh.fallback_caption', {pct: capPct, date: calDateStr});
                    fallbackEl.hidden = false;
                } else {
                    fallbackEl.hidden = true;
                    fallbackEl.textContent = '';
                }
            }
        } else {
            if (percentEl) {
                percentEl.style.display = 'none';
                percentEl.textContent = '';
            }
            if (fallbackEl) {
                fallbackEl.textContent = BYD.i18n.t('soh.unavailable_caption');
                fallbackEl.hidden = false;
            }
        }

        // Calibration anchor — separate "Last verified" subline. Hidden when
        // we're already showing the calibration value as the primary readout
        // (caption above already names the date), otherwise visible.
        var calEl = document.getElementById('sohCalibrationAnchor');
        if (calEl) {
            if (calSoh > 0 && displaySource !== 'calibration') {
                calEl.textContent = BYD.i18n.t('soh.last_verified', {pct: this._localNum(calSoh, 1, 1), date: calDateStr});
                calEl.style.display = 'block';
            } else {
                calEl.style.display = 'none';
            }
        }

        // Battery-capacity row — summary + source caption
        var summaryEl = document.getElementById('sohCapacitySummary');
        var sourceEl = document.getElementById('sohCapacitySource');
        if (summaryEl) {
            if (nominalSet) {
                var pieces = [this._localNum(data.nominalCapacityKwh, 1, 1) + ' ' + BYD.i18n.t('soh.kwh_unit')];
                if (data.modelId) pieces.push(this._formatModelId(data.modelId));
                summaryEl.textContent = pieces.join(' · ');
            } else {
                summaryEl.textContent = BYD.i18n.t('soh.tap_to_set');
            }
        }
        if (sourceEl) {
            var sourceKey = {
                user: 'soh.nominal_source_user',
                auto: 'soh.nominal_source_auto',
                user_model: 'soh.nominal_source_model',
                user_model_variant: 'soh.nominal_source_car'
            }[data.nominalSource];
            sourceEl.textContent = sourceKey ? '(' + BYD.i18n.t(sourceKey) + ')' : '';
        }

        // Metadata
        setEl('sohDetailNominal', nominalSet ? this._localNum(data.nominalCapacityKwh, 1, 1) + ' kWh' : '--');

        if (data.lastUpdated && data.lastUpdated > 0) {
            var d = new Date(data.lastUpdated);
            var lang = BYD.i18n.getLang();
            setEl('sohDetailUpdated', d.toLocaleDateString(lang) + ' ' + BYD.clock.time(d, lang));
        } else {
            setEl('sohDetailUpdated', '--');
        }

        // Hint
        var hint = document.getElementById('sohDetailHint');
        if (hint) {
            if (!nominalSet && displaySource !== 'oem') {
                hint.style.display = '';
                hint.textContent = BYD.i18n.t('soh.set_battery_capacity_prompt');
            } else if (!data.hasEstimate) {
                hint.style.display = '';
                hint.textContent = BYD.i18n.t('performance.soh_no_estimate');
            } else {
                hint.style.display = 'none';
            }
        }

        // Frame mismatch banner — same logic as native dialog: PHEV-only
        // (BEV daemon never populates frameAnchor.mismatch), gated on the
        // anchor having stabilized. Also serves as the landing target for
        // the vehicle.health.soh.frame_mismatch push notification.
        var fa = data.frameAnchor || {};
        var mismatch = !!fa.mismatch && (typeof fa.peakKwh === 'number') && fa.peakKwh > 0;
        var banner = document.getElementById('sohFrameMismatchBanner');
        var bodyEl = document.getElementById('sohFrameMismatchBody');
        var actionBtn = document.getElementById('sohFrameMismatchAction');
        if (banner) {
            if (mismatch && nominalSet) {
                banner.style.display = '';
                if (bodyEl) {
                    bodyEl.textContent = BYD.i18n.t('soh.frame_mismatch_body', {
                        peak: this._localNum(fa.peakKwh, 1, 1),
                        nominal: this._localNum(data.nominalCapacityKwh, 1, 1)
                    });
                }
                if (actionBtn && !actionBtn._sohWired) {
                    actionBtn._sohWired = true;
                    var self = this;
                    actionBtn.addEventListener('click', function () {
                        self.applyObservedNominal(fa.peakKwh, actionBtn);
                    });
                }
                // Refresh the captured peakKwh on every poll so the click
                // handler always sees the latest reading. Without this, a
                // banner shown on the first poll would stale the value
                // even after the daemon raised the peak.
                if (actionBtn) actionBtn._sohPeakKwh = fa.peakKwh;
            } else {
                banner.style.display = 'none';
            }
        }
    },

    /**
     * One-tap "Use observed value": POST the observed peak as the user nominal.
     * Mirrors the native MainActivity.applyObservedNominal flow so both
     * surfaces stay in lockstep.
     */
    applyObservedNominal: function(observedKwhArg, btn) {
        // Read live peak from the button (set every poll) so a banner that's
        // been visible for a few cycles uses the current value, not the
        // one captured at first render.
        var observedKwh = (btn && typeof btn._sohPeakKwh === 'number')
            ? btn._sohPeakKwh : observedKwhArg;
        if (!(observedKwh > 0)) return;
        var self = this;
        var originalLabel = btn ? btn.textContent : '';
        if (btn) {
            btn.disabled = true;
            btn.textContent = BYD.i18n.t('soh.use_observed_value_pending') || 'Saving…';
        }
        var rounded = Math.round(observedKwh * 10) / 10;
        fetch('/api/performance/soh/nominal', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ nominalKwh: rounded })
        }).then(function (resp) {
            return resp.json().catch(function () { return {}; }).then(function (j) {
                return { ok: resp.ok && j.success !== false, body: j };
            });
        }).then(function (r) {
            if (r.ok) {
                if (BYD.core && BYD.core.showToast) {
                    BYD.core.showToast(
                        BYD.i18n.t('soh.observed_value_saved', { kwh: self._localNum(rounded, 1, 1) }),
                        'success');
                }
                // Re-fetch so the banner hides and the headline updates without a reload.
                self.fetchSohStatus();
            } else {
                if (btn) {
                    btn.disabled = false;
                    btn.textContent = originalLabel;
                }
                if (BYD.core && BYD.core.showToast) {
                    BYD.core.showToast(
                        BYD.i18n.t('soh.observed_value_failed',
                            { error: (r.body && r.body.error) || 'unknown' }),
                        'warning');
                }
            }
        }).catch(function (e) {
            if (btn) {
                btn.disabled = false;
                btn.textContent = originalLabel;
            }
            if (BYD.core && BYD.core.showToast) {
                BYD.core.showToast(
                    BYD.i18n.t('soh.observed_value_failed', { error: self._errorText(e) }),
                    'warning');
            }
        });
    },

    /**
     * Deep link from the native Diagnostics 12V tile (/performance#batt12v):
     * Battery tab + scroll to the 12V history card (same chart/API as phone).
     */
    _openBatt12vDeepLink() {
        if (window.location.hash !== '#batt12v') return;
        const batteryTab = document.querySelector('.bottom-tab[data-tab-target="battery"]');
        if (batteryTab && this._detectActiveTab() !== 'battery') {
            batteryTab.click();
        } else if (this._shouldRunBatteryReports()) {
            this.fetchBatteryHealth();
        }
        var self = this;
        setTimeout(function () { self._scrollToBatt12vCard(); }, 0);
    },

    _scrollToBatt12vCard: function () {
        if (window.location.hash !== '#batt12v') return;
        requestAnimationFrame(function () {
            var card = document.getElementById('voltageChartCard');
            if (card && card.scrollIntoView) {
                try { card.scrollIntoView(true); } catch (_) {
                    card.scrollIntoView();
                }
            }
        });
    },

    _openSohFix() {
        this._sohFixPending = window.location.hash === '#soh-fix';
        if (!this._sohFixPending) return;
        const batteryTab = document.querySelector('.bottom-tab[data-tab-target="battery"]');
        if (batteryTab && this._detectActiveTab() !== 'battery') {
            // The real tab click updates hidden panels, aria state and lifecycle.
            batteryTab.click();
        } else if (this._shouldRunBatteryReports() && this.sohPollInterval) {
            // Already on Battery: request fresh mismatch status for the link.
            this.fetchSohStatus();
        }
    },

    /**
     * Scroll the SOH detail card into view and pulse the frame-mismatch
     * banner so the deep-link click from the push notification is
     * immediately obvious. No-op if the SOH card isn't on the page or the
     * banner is hidden (mismatch already cleared between notification fire
     * and page open — race-tolerant).
     */
    _scrollToSohFixBanner: function() {
        var banner = document.getElementById('sohFrameMismatchBanner');
        var card = document.getElementById('sohDetailCard');
        // Wait one frame so the just-rendered banner has its computed style
        // before we scroll/animate. Without rAF the scroll target can be
        // off-screen if the SOH tab content was lazily expanded.
        requestAnimationFrame(function () {
            if (card && card.scrollIntoView) {
                try { card.scrollIntoView({ behavior: 'smooth', block: 'center' }); } catch (_) {
                    card.scrollIntoView();
                }
            }
            if (banner && banner.style.display !== 'none') {
                banner.style.transition = 'box-shadow 600ms ease-out';
                banner.style.boxShadow = '0 0 0 4px rgba(255,176,0,0.45)';
                setTimeout(function () { banner.style.boxShadow = ''; }, 1500);
            }
        });
    },

    _formatModelId: function(id) {
        // Best-effort: capitalize first letter. Manifest titles aren't cached
        // here; the modal has the full list when the user opens it.
        if (!id) return '';
        var fallback = id.charAt(0).toUpperCase() + id.slice(1);
        return BYD.i18n.modelName(id, fallback);
    },

    // ==================== SOH Capacity Modal ====================

    openSohCapacityModal: function() {
        var self = this;
        var backdrop = document.getElementById('sohCapacityModalBackdrop');
        if (!backdrop) return;

        // Pre-populate the inputs from the current status
        var input = document.getElementById('sohCapacityModalInput');
        var modelSel = document.getElementById('sohCapacityModalModel');
        var saveButton = document.getElementById('sohCapacityModalSave');
        if (input) input.value = '';
        if (modelSel) modelSel.innerHTML = '';
        if (saveButton) saveButton.disabled = false;
        this._sohModelChanged = false;
        // Only an owner edit makes the capacity typed; the prefills below do not.
        this._sohKwhEdited = false;
        this._sohPrefillKwh = null;
        if (input && !input._sohEditWired) {
            input._sohEditWired = true;
            input.addEventListener('input', function() { self._sohKwhEdited = true; });
        }

        // Fetch current state in parallel: nominal + model + manifest
        var nominalReq = new XMLHttpRequest();
        nominalReq.open('GET', '/api/performance/soh/nominal', true);
        nominalReq.onload = function() {
            try {
                var data = JSON.parse(nominalReq.responseText);
                if (input && typeof data.nominalKwh === 'number') {
                    input.value = data.nominalKwh.toFixed(1);
                    self._sohPrefillKwh = data.nominalKwh;
                }
            } catch (e) {}
        };
        nominalReq.send();

        var manifestReq = new XMLHttpRequest();
        manifestReq.open('GET', '/api/models/manifest', true);
        manifestReq.onload = function() {
            try {
                var manifest = JSON.parse(manifestReq.responseText);
                self._populateModelDropdown(manifest);
                // Sync current selected model. Setting `select.value`
                // programmatically does NOT dispatch a `change` event, so we
                // also need to populate the kWh input from the model's
                // nominal whenever the saved-nominal fetch came back empty
                // (fresh install, never customised). Without this fallback
                // the input renders blank even though Seal (or whichever
                // model) is selected, leaving the user with no default.
                var selReq = new XMLHttpRequest();
                selReq.open('GET', '/api/models/selected', true);
                selReq.onload = function() {
                    try {
                        var sel = JSON.parse(selReq.responseText);
                        var modelId = (sel && sel.selectedModelId)
                            ? sel.selectedModelId : '';
                        if (modelSel) modelSel.value = modelId;
                        if (input && (!input.value || input.value === '')) {
                            var kwh = self._modelNominalById[modelId];
                            if (typeof kwh === 'number' && kwh > 0) {
                                input.value = kwh.toFixed(1);
                                self._sohPrefillKwh = kwh;
                            }
                        }
                    } catch (e) {}
                };
                selReq.send();
            } catch (e) {}
        };
        manifestReq.send();

        backdrop.style.display = 'flex';
    },

    _populateModelDropdown: function(manifest) {
        var modelSel = document.getElementById('sohCapacityModalModel');
        if (!modelSel) return;
        modelSel.innerHTML = '';
        var models = (manifest && manifest.models) ? manifest.models : [];
        var custom = document.createElement('option');
        custom.value = '';
        custom.textContent = BYD.i18n.t('charge.filter_custom');
        modelSel.appendChild(custom);
        // Cache so the change handler can look up nominalKwh by id without
        // re-parsing the manifest each time the user moves the dropdown.
        this._modelNominalById = {};
        this._modelPackChoiceById = {};
        for (var i = 0; i < models.length; i++) {
            var m = models[i];
            var opt = document.createElement('option');
            opt.value = m.id || '';
            // Manifest's canonical user-facing string is "name"; older
            // copies used "title". Fall back to id when neither is set.
            var canonicalName = m.name || m.title || m.id || '';
            opt.textContent = BYD.i18n.modelName(m.id, canonicalName);
            modelSel.appendChild(opt);
            // Gross nameplate for every drivetrain. PHEV remainKwh is corrected
            // to the gross frame at the HAL read boundary (the BYD HAL reports
            // PHEV energy at half scale), so the SOH formula is gross-framed and
            // the prefilled nominal must be gross too. (The old usableKwh prefer
            // was a rationalization of that half-scale artifact — removed.)
            if (m.id && typeof m.nominalKwh === 'number' && m.nominalKwh > 0) {
                this._modelNominalById[m.id] = m.nominalKwh;
                // Sold with several pack sizes: the car picks its own.
                this._modelPackChoiceById[m.id] = Array.isArray(m.packKwh) && m.packKwh.some(function(k) {
                    return typeof k === 'number' && k > 0 && k !== m.nominalKwh;
                });
            }
        }
        // Auto-fill the kWh input when the user changes model so the
        // displayed capacity reflects the new pack rather than the old
        // one. Mirrors the Android dialog's behavior.
        var self = this;
        modelSel.onchange = function() {
            self._sohModelChanged = true;
            var input = document.getElementById('sohCapacityModalInput');
            if (!input) return;
            var kwh = self._modelNominalById[modelSel.value];
            if (typeof kwh === 'number' && kwh > 0) {
                input.value = kwh.toFixed(1);
                self._sohKwhEdited = false;
                self._sohPrefillKwh = kwh;
            }
        };
    },

    closeSohCapacityModal: function() {
        var backdrop = document.getElementById('sohCapacityModalBackdrop');
        if (backdrop) backdrop.style.display = 'none';
    },

    saveSohCapacity: function() {
        var self = this;
        var input = document.getElementById('sohCapacityModalInput');
        var modelSel = document.getElementById('sohCapacityModalModel');
        var saveButton = document.getElementById('sohCapacityModalSave');
        var kwh = input ? parseFloat(input.value) : NaN;
        // An untouched prefill saves the exact figure it shows rounded (82.56 as "82.6").
        if (!this._sohKwhEdited && typeof this._sohPrefillKwh === 'number' && input
                && input.value === this._sohPrefillKwh.toFixed(1)) {
            kwh = this._sohPrefillKwh;
        }
        if (isNaN(kwh) || kwh < 5 || kwh > 120) {
            alert(self._labelValue(BYD.i18n.t('soh.modal_capacity_label'), '5 - 120'));
            return;
        }
        var modelId = modelSel ? modelSel.value : '';
        // The untouched default of a model with several pack sizes is not a typed capacity:
        // the car picks its size, as for a plain model pick.
        var defaultKwh = this._modelNominalById ? this._modelNominalById[modelId] : undefined;
        var keepDefault = !this._sohKwhEdited && !!modelId
            && !!(this._modelPackChoiceById && this._modelPackChoiceById[modelId])
            && typeof defaultKwh === 'number' && !!input && input.value === defaultKwh.toFixed(1);

        // fetch(), not XMLHttpRequest: the app's WebView re-sends an XHR POST as a GET, so
        // the model and capacity picked here on the head unit were never saved.
        function postJson(url, payload, successKey, done) {
            fetch(url, {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify(payload),
                credentials: 'same-origin'
            }).then(function(response) {
                return response.json().then(function(data) { return data || {}; }, function() { return {}; })
                    .then(function(data) {
                        if (response.ok && data[successKey] === true) {
                            done(null);
                        } else {
                            done(data.error || ('HTTP ' + response.status));
                        }
                    });
            }, function() { done(BYD.i18n.t('errors.network')); });
        }

        function finish(error) {
            if (saveButton) saveButton.disabled = false;
            if (error) {
                alert(error);
                return;
            }
            self.closeSohCapacityModal();
            self.fetchSohStatus();
        }

        function saveNominal() {
            postJson(
                '/api/performance/soh/nominal',
                { nominalKwh: kwh },
                'success',
                finish
            );
        }

        if (saveButton) saveButton.disabled = true;
        if (this._sohModelChanged) {
            if (modelId) {
                postJson(
                    '/api/models/selected',
                    { modelId: modelId, nominalKwh: keepDefault ? null : kwh },
                    'ok',
                    finish
                );
            } else {
                postJson(
                    '/api/models/selected',
                    { clearModelSelection: true },
                    'ok',
                    function(error) {
                        if (error) {
                            finish(error);
                        } else {
                            saveNominal();
                        }
                    }
                );
            }
        } else if (keepDefault) {
            finish(null);
        } else {
            saveNominal();
        }
    },

    resetSohCapacityToAuto: function() {
        var self = this;
        // fetch(), not XMLHttpRequest (the app's WebView turns an XHR POST into a GET)
        fetch('/api/performance/soh/nominal', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ nominalKwh: null }),
            credentials: 'same-origin'
        }).then(function() {
            self.closeSohCapacityModal();
            self.fetchSohStatus();
        }, function() {
            self.closeSohCapacityModal();
        });
    },

    async resetSoh() {
        const ask = BYD.i18n.t('performance.confirm_reset_soh');
        const ok = (BYD.utils && typeof BYD.utils.confirmDialog === 'function')
            ? await BYD.utils.confirmDialog({
                title: BYD.i18n.t('performance.btn_reset'),
                body: ask,
                confirmLabel: BYD.i18n.t('performance.btn_reset'),
                danger: true
            })
            : confirm(ask);
        if (!ok) {
            return;
        }

        try {
            const resp = await fetch('/api/performance/soh/reset', { method: 'POST' });
            const data = await resp.json();
            if (data.success) {
                if (BYD.utils && BYD.utils.toast) {
                    BYD.utils.toast(BYD.i18n.t('performance.soh_reset_toast'), 'success');
                } else {
                    alert(BYD.i18n.t('performance.soh_reset_alert'));
                }
                // Refresh the card
                this.fetchSohStatus();
            } else {
                this._resetSohError(BYD.i18n.t('performance.reset_failed', {error: data.error || BYD.i18n.t('errors.generic')}));
            }
        } catch (e) {
            this._resetSohError(BYD.i18n.t('performance.reset_failed', {error: this._errorText(e)}));
        }
    },

    _resetSohError(msg) {
        if (BYD.utils && BYD.utils.toast) BYD.utils.toast(msg, 'error');
        else alert(msg);
    },

    // fetch() rejects with the browser's English TypeError ("Failed to fetch", "Load failed").
    _errorText(e) {
        if (e && e.name === 'TypeError') return BYD.i18n.t('errors.network');
        return (e && e.message) || BYD.i18n.t('errors.network');
    },

    toggleAllResetCategories(checked) {
        const boxes = document.querySelectorAll('#resetCategoriesList input[type=checkbox]');
        boxes.forEach(b => { b.checked = checked; });
    },

    async runReset() {
        const boxes = document.querySelectorAll('#resetCategoriesList input[type=checkbox]:checked');
        const categories = Array.from(boxes).map(b => b.dataset.cat);
        if (categories.length === 0) {
            alert(BYD.i18n.t('performance.select_one_category'));
            return;
        }

        const labelLookup = {
            trips: BYD.i18n.t('performance.cat_trips'),
            socHistory: BYD.i18n.t('performance.cat_soc_history'),
            soh: BYD.i18n.t('performance.cat_soh'),
            abrpToken: BYD.i18n.t('performance.cat_abrp_token'),
            bydCloud: BYD.i18n.t('performance.cat_byd_cloud'),
            mediaRecordings: BYD.i18n.t('performance.cat_recordings'),
            mediaSurveillance: BYD.i18n.t('performance.cat_sentry_events'),
            mediaProximity: BYD.i18n.t('performance.cat_proximity'),
            mediaTrips: BYD.i18n.t('performance.cat_trip_telemetry')
        };
        const list = categories.map(c => '• ' + (labelLookup[c] || c)).join('\n');
        const confirmMsg = BYD.i18n.t('performance.confirm_reset_categories', {list: list});
        if (!confirm(confirmMsg)) return;

        try {
            const resp = await fetch('/api/performance/reset', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ categories })
            });
            const data = await resp.json();
            if (!data.success) {
                alert(BYD.i18n.t('performance.reset_failed', {error: data.error || BYD.i18n.t('errors.generic')}));
                return;
            }

            // Build a per-category summary from the response
            const lines = [];
            let anyFailed = false;
            for (const cat of categories) {
                const r = (data.results || {})[cat] || {};
                const label = labelLookup[cat] || cat;
                if (r.success) {
                    let detail = '';
                    if (r.rowsDeleted !== undefined) detail = ' ' + BYD.i18n.t('performance.rows_paren', {n: r.rowsDeleted});
                    else if (r.filesDeleted !== undefined) detail = ' ' + BYD.i18n.t('performance.files_paren', {n: r.filesDeleted});
                    lines.push('✓ ' + label + detail);
                } else {
                    anyFailed = true;
                    lines.push('✗ ' + this._labelValue(label, r.error || BYD.i18n.t('performance.failed')));
                }
            }

            // A failed category must not read as a completed reset.
            if (BYD.utils && BYD.utils.toast) {
                if (anyFailed) BYD.utils.toast(BYD.i18n.t('performance.reset_partial'), 'warning');
                else BYD.utils.toast(BYD.i18n.t('performance.reset_complete'), 'success');
            }
            alert(lines.join('\n'));

            // Clear checkboxes; refresh visible cards
            this.toggleAllResetCategories(false);
            try { this.fetchSohStatus(); } catch (_) {}
        } catch (e) {
            alert(BYD.i18n.t('performance.reset_failed', {error: this._errorText(e)}));
        }
    }
};
