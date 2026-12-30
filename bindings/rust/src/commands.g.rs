// 本文件由 scripts/gen-bindings.py 从 docs/go-migration/COMMANDS.md 生成。
// 不要手改 —— 改了会在下一次生成时被覆盖,而且四方比对会红。
#![allow(dead_code)]

use serde_json::Value;

/// ABI 版本。真值在 core/ffi/abi.go,这里是生成出来的副本。
pub const LP_ABI: i32 = 1;

/// 全部命令名。比对门禁(COMMANDS.md ↔ Go 注册表 ↔ 各端绑定)用这份。
pub const ALL_COMMANDS: &[&str] = &[
    "emby.aggregateOverview",
    "emby.aggregateSearch",
    "emby.rankingCategories",
    "emby.rankingFetch",
    "emby.aggregateVersions",
    "emby.blockedList",
    "emby.counts",
    "emby.currentSession",
    "emby.getFilters",
    "emby.isAdmin",
    "emby.itemDetail",
    "emby.itemMedia",
    "emby.listCollections",
    "emby.collectionItems",
    "emby.listFavorites",
    "emby.listItems",
    "emby.listItemsPage",
    "emby.listLatest",
    "emby.listNextUp",
    "emby.listRandom",
    "emby.listResume",
    "emby.login",
    "emby.logout",
    "emby.personDetail",
    "emby.personItems",
    "emby.permissions",
    "emby.refreshItem",
    "emby.relogin",
    "emby.reportProgress",
    "emby.scanLibraries",
    "emby.search",
    "emby.searchSuggest",
    "emby.seasonEpisodes",
    "emby.seriesSeasons",
    "emby.providers",
    "emby.setBlocked",
    "emby.setFavorite",
    "emby.setPlayed",
    "emby.hideResume",
    "emby.similarItems",
    "emby.views",
    "emby.watchHistoryClear",
    "emby.watchHistoryDelete",
    "emby.watchHistoryList",
    "emby.watchHistoryRestoreCandidate",
    "emby.watchHistoryScanRestore",
    "emby.writebackClearFinished",
    "emby.writebackRetry",
    "emby.writebackStatus",
    "account.batchAddServers",
    "account.batchParse",
    "account.clearAccountIcon",
    "account.getCrossServerResume",
    "account.icon",
    "account.listAccounts",
    "account.parseDeepLink",
    "account.probeAccounts",
    "account.probeLine",
    "account.probeLines",
    "account.removeAccount",
    "account.reorderAccounts",
    "account.setAccountIconFile",
    "account.setActiveLine",
    "account.setActiveServer",
    "account.setCrossServerResume",
    "account.setLines",
    "account.startupDeepLink",
    "account.syncLines",
    "account.testConnection",
    "account.updateAccount",
    "player.addSubtitle",
    "player.chapterInfo",
    "player.getMpvConf",
    "player.getPlaybackPrefs",
    "player.getScreenshotDir",
    "player.getSkipRange",
    "player.mpvCommand",
    "player.mpvGet",
    "player.mpvSet",
    "player.opts",
    "player.play",
    "player.playExternal",
    "player.playLocal",
    "player.playUrl",
    "player.screenshot",
    "player.seek",
    "player.setAspectRatio",
    "player.setAudioDelay",
    "player.setHwdec",
    "player.setMpvConf",
    "player.setMute",
    "player.setPause",
    "player.danmakuSet",
    "player.setDanmakuEnabled",
    "player.setDanmakuStyle",
    "player.getDanmakuStyle",
    "player.danmakuLayout",
    "player.danmakuHeatmap",
    "player.setPlaybackPrefs",
    "player.setScreenshotDir",
    "player.setSecondarySub",
    "player.setSecondarySubOpts",
    "player.setShaderLevel",
    "player.setSkipRange",
    "player.setSpeed",
    "player.setSubDelay",
    "player.setSubStyle",
    "player.getSubStyle",
    "player.interpLevels",
    "player.setInterpLevel",
    "player.interpInstall",
    "player.setTrack",
    "player.setTrackRegexes",
    "player.setVolume",
    "player.shaderLevels",
    "player.arnetState",
    "player.arnetPrepare",
    "player.arnetRemove",
    "player.status",
    "player.stopPlayback",
    "player.takePending",
    "player.thumbnail",
    "player.tracks",
    "player.translateSubtitle",
    "player.cancelTranslate",
    "player.translateStatus",
    "player.restyleTranslatedSub",
    "player.exportTranslatedSub",
    "player.openTranslatedSubFolder",
    "player.asrTranslate",
    "player.cancelAsrTranslate",
    "player.asrTranslateStatus",
    "player.validateTrackRegex",
    "player.windowClose",
    "player.windowOpen",
    "player.reportExternalState",
    "source.currentSource",
    "source.listDir",
    "source.login",
    "source.formSchema",
    "source.play",
    "source.search",
    "source.watchdog",
    "source.caps",
    "source.home",
    "source.category",
    "source.searchItems",
    "source.person",
    "source.detail",
    "source.playItem",
    "source.continueWatching",
    "source.createSources",
    "source.addSources",
    "source.setAggregate",
    "source.setHost",
    "source.removeGroup",
    "source.serverMenus",
    "source.runCommand",
    "source.aggregateSearch",
    "source.switchCandidates",
    "source.checkAll",
    "source.setFavorite",
    "source.isFavorite",
    "source.favorites",
    "source.history",
    "source.linkSwitch",
    "danmaku.autoLoad",
    "danmaku.cacheClear",
    "danmaku.cacheSize",
    "danmaku.episodes",
    "danmaku.filter",
    "danmaku.getDanmakuConfig",
    "danmaku.getOfficialDanmaku",
    "danmaku.importBlocklist",
    "danmaku.load",
    "danmaku.loadLocal",
    "danmaku.match",
    "danmaku.lastMatch",
    "danmaku.minAutoScore",
    "danmaku.search",
    "danmaku.setDanmakuConfig",
    "danmaku.getBlockwords",
    "danmaku.setBlockwords",
    "download.andApplyUpdate",
    "download.clearCompleted",
    "download.enqueue",
    "download.enqueueSeason",
    "download.list",
    "download.pause",
    "download.remove",
    "download.resume",
    "download.setThreads",
    "prefs.applyPrefs",
    "prefs.cfProxyDisable",
    "prefs.cfProxyEnable",
    "prefs.cfProxyStatus",
    "prefs.cfSpeedTest",
    "prefs.configExportQr",
    "prefs.configImportQr",
    "prefs.backupExport",
    "prefs.backupImport",
    "prefs.backupPreview",
    "prefs.getHomeSettings",
    "prefs.getPrefetchSettings",
    "prefs.getPrefs",
    "prefs.getPreloadSettings",
    "prefs.getProxy",
    "prefs.getUpdateSettings",
    "prefs.getWritebackSettings",
    "prefs.iconLibrary",
    "prefs.setIconSources",
    "prefs.preloadCancel",
    "prefs.preloadItem",
    "prefs.setDetailBlur",
    "prefs.setHomeSettings",
    "prefs.setPrefetchSettings",
    "prefs.setPrefs",
    "prefs.pushSearch",
    "prefs.setPreloadSettings",
    "prefs.setProxy",
    "prefs.setUpdateSettings",
    "prefs.setWritebackSettings",
    "prefs.getAiTranslate",
    "prefs.setAiTranslate",
    "prefs.testAiTranslate",
    "prefs.getAsr",
    "prefs.setAsr",
    "prefs.probeAsrHardware",
    "prefs.downloadAsrEngine",
    "prefs.downloadAsrModel",
    "prefs.deleteAsrModel",
    "prefs.purgeLegacyWhisperModels",
    "system.cacheSize",
    "system.cancelUpdate",
    "system.capabilities",
    "system.checkUpdate",
    "system.clearCache",
    "system.dataPaths",
    "system.downloadUpdate",
    "system.exportDiagnostics",
    "system.installUpdate",
    "system.sendReport",
    "system.openDataDir",
    "system.shortcutStatus",
    "system.makeShortcut",
    "system.pickDirectory",
    "system.pickFile",
    "system.pickLocalFolder",
    "system.ping",
    "system.updateProgress",
    "system.afdianSponsorUrl",
    "system.afdianVerify",
    "companion.start",
    "companion.status",
    "companion.setEnabled",
    "companion.setNowPlaying",
    "sync.traktAccount",
    "sync.traktDeviceCode",
    "sync.traktPoll",
    "sync.traktLogout",
    "sync.traktCalendar",
    "sync.ducklogAccount",
    "sync.ducklogDeviceCode",
    "sync.ducklogPoll",
    "sync.ducklogLogout",
    "sync.ducklogCalendar",
    "sync.migrateTraktToDucklog",
    "sync.bangumiAccount",
    "sync.bangumiAuthorizeUrl",
    "sync.bangumiExchange",
    "sync.bangumiLoginToken",
    "sync.bangumiLogout",
    "sync.bangumiSummary",
    "sync.bangumiCalendar",
    "sync.calendarLibrary",
    "sync.calendarDue",
    "sync.webdavGetConfig",
    "sync.webdavSetConfig",
    "sync.webdavTest",
    "sync.webdavResolveInitial",
    "sync.webdavSyncNow",
    "sync.webdavStatus",
    "sync.webdavChangePassphrase",
    "sync.webdavDisable",
    "sync.webdavDisconnect",
    "sync.webdavResetBackoff",
    "plugin.list",
    "plugin.pendingRestart",
    "plugin.inspect",
    "plugin.installFile",
    "plugin.installFromRepo",
    "plugin.uninstall",
    "plugin.cancelUninstall",
    "plugin.setEnabled",
    "plugin.disableAll",
    "plugin.restoreAll",
    "plugin.rollback",
    "plugin.setLocked",
    "plugin.skipVersion",
    "plugin.detail",
    "plugin.setSetting",
    "plugin.clearData",
    "plugin.errorDetail",
    "plugin.market",
    "plugin.repos",
    "plugin.addRepo",
    "plugin.removeRepo",
    "plugin.setGithubPrefix",
    "plugin.setAutoUpdate",
    "plugin.updates",
    "plugin.updateAll",
    "plugin.takeovers",
    "plugin.setTakeover",
    "plugin.devLoad",
    "plugin.devUnload",
    "plugin.devList",
    "plugin.setCapabilities",
    "plugin.appEvent",
    "plugin.anchors",
    "plugin.settingsSections",
    "sync.traktRequest",
    "sync.bangumiRequest",
    "sync.ducklogRequest",
    "player.getSubtitleText",
    "plugin.setEnv",
    "plugin.shellResult",
    "plugin.themes",
    "plugin.activeTheme",
    "plugin.setActiveTheme",
    "plugin.themeFailed",
    "plugin.wallpapers",
    "plugin.activeWallpaper",
    "plugin.initialWallpaper",
    "plugin.setActiveWallpaper",
    "plugin.playerSurfaces",
    "plugin.sidebar",
    "plugin.homeSections",
    "plugin.homeItems",
    "plugin.pageTakeovers",
    "plugin.searchActions",
    "plugin.backRequest",
    "plugin.playerKey",
    "plugin.setCookies",
    "plugin.ui.mount",
    "plugin.ui.unmount",
    "plugin.ui.event",
    "plugin.ui.viewport",
    "uhd.login",
    "uhd.loginCode",
    "uhd.buildAuthorizeUrl",
    "uhd.logout",
    "uhd.traffic",
    "uhd.subscription",
    "uhd.getLibraryPrefs",
    "uhd.setLibraryPrefs",
    "uhd.hot",
    "uhd.calendarDays",
    "uhd.calendarItems",
    "uhd.speedTestNetworkInfo",
    "uhd.speedTestRun",
    "uhd.watchPartyCreate",
    "uhd.watchPartyJoin",
    "uhd.watchPartyStatus",
    "uhd.watchPartyControl",
    "uhd.watchPartyLeave",
    "uhd.watchPartyKick",
    "uhd.watchPartySetLocked",
    "uhd.watchPartyTransferHost",
    "uhd.watchPartyClose",
    "uhd.teamSetApiKey",
    "uhd.teamHasApiKey",
    "uhd.teamOverview",
    "uhd.teamUpdateSettings",
    "uhd.teamCollections",
    "uhd.teamUploadCollectionCover",
    "uhd.teamDeleteCollectionCover",
    "uhd.teamMembers",
    "uhd.teamCreateMember",
    "uhd.teamGetMember",
    "uhd.teamUpdateMember",
    "uhd.teamDeleteMember",
    "uhd.teamSetMemberPassword",
    "uhd.teamSetMemberTraffic",
    "mihomo.start",
    "mihomo.stop",
    "mihomo.status",
    "mihomo.logs",
    "localmedia.getSettings",
    "localmedia.setSettings",
    "localmedia.getSourceConfig",
    "localmedia.setSourceConfig",
    "localmedia.scan",
    "localmedia.cancelScan",
    "localmedia.scanStatus",
    "localmedia.unmatched",
    "localmedia.aiRecognizeUnmatched",
    "localmedia.searchMatch",
    "localmedia.applyMatch",
    "localmedia.reportMediaInfo",
    "localmedia.refreshRules",
    "clouddrive.listDrivers",
    "clouddrive.startQR",
    "clouddrive.pollQR",
    "clouddrive.cancelQR",
    "clouddrive.loginPassword",
    "clouddrive.sendSMS",
    "clouddrive.loginSMS",
    "clouddrive.loginCookie",
    "clouddrive.loginToken",
    "clouddrive.listSpaces",
    "clouddrive.setSpace",
    "subtitles.search",
    "subtitles.expand",
    "subtitles.download",
    "subtitles.beginVerify",
    "subtitles.verifyChallenge",
    "subtitles.getConfig",
    "subtitles.setConfig",
    "subtitles.cleanup",
    "subtitles.suggestZh",
];

/// 核心层命令的类型化包装。**生成的,不要手写。**
///
/// ⚠️ `lp_next_event` 不在这里暴露:有且仅有一个消费者线程能调它,
/// 事件循环必须由 `CoreClient` 单线程独占并转发。
pub trait LinPlayerCommands {
    type Error;

    /// 发一条命令并等待 result 事件返回。
    fn call(&self, command: &str, args: Value) -> Result<Value, Self::Error>;

    // ---- Emby 浏览与详情 · emby.* (49 条) ----
    fn emby_aggregate_overview(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("emby.aggregateOverview", args)
    }
    fn emby_aggregate_search(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("emby.aggregateSearch", args)
    }
    fn emby_ranking_categories(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("emby.rankingCategories", args)
    }
    fn emby_ranking_fetch(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("emby.rankingFetch", args)
    }
    fn emby_aggregate_versions(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("emby.aggregateVersions", args)
    }
    fn emby_blocked_list(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("emby.blockedList", args)
    }
    fn emby_counts(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("emby.counts", args)
    }
    fn emby_current_session(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("emby.currentSession", args)
    }
    fn emby_get_filters(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("emby.getFilters", args)
    }
    fn emby_is_admin(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("emby.isAdmin", args)
    }
    fn emby_item_detail(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("emby.itemDetail", args)
    }
    fn emby_item_media(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("emby.itemMedia", args)
    }
    fn emby_list_collections(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("emby.listCollections", args)
    }
    fn emby_collection_items(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("emby.collectionItems", args)
    }
    fn emby_list_favorites(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("emby.listFavorites", args)
    }
    fn emby_list_items(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("emby.listItems", args)
    }
    fn emby_list_items_page(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("emby.listItemsPage", args)
    }
    fn emby_list_latest(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("emby.listLatest", args)
    }
    fn emby_list_next_up(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("emby.listNextUp", args)
    }
    fn emby_list_random(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("emby.listRandom", args)
    }
    fn emby_list_resume(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("emby.listResume", args)
    }
    fn emby_login(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("emby.login", args)
    }
    fn emby_logout(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("emby.logout", args)
    }
    fn emby_person_detail(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("emby.personDetail", args)
    }
    fn emby_person_items(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("emby.personItems", args)
    }
    fn emby_permissions(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("emby.permissions", args)
    }
    fn emby_refresh_item(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("emby.refreshItem", args)
    }
    fn emby_relogin(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("emby.relogin", args)
    }
    fn emby_report_progress(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("emby.reportProgress", args)
    }
    fn emby_scan_libraries(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("emby.scanLibraries", args)
    }
    fn emby_search(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("emby.search", args)
    }
    fn emby_search_suggest(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("emby.searchSuggest", args)
    }
    fn emby_season_episodes(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("emby.seasonEpisodes", args)
    }
    fn emby_series_seasons(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("emby.seriesSeasons", args)
    }
    fn emby_providers(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("emby.providers", args)
    }
    fn emby_set_blocked(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("emby.setBlocked", args)
    }
    fn emby_set_favorite(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("emby.setFavorite", args)
    }
    fn emby_set_played(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("emby.setPlayed", args)
    }
    fn emby_hide_resume(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("emby.hideResume", args)
    }
    fn emby_similar_items(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("emby.similarItems", args)
    }
    fn emby_views(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("emby.views", args)
    }
    fn emby_watch_history_clear(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("emby.watchHistoryClear", args)
    }
    fn emby_watch_history_delete(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("emby.watchHistoryDelete", args)
    }
    fn emby_watch_history_list(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("emby.watchHistoryList", args)
    }
    fn emby_watch_history_restore_candidate(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("emby.watchHistoryRestoreCandidate", args)
    }
    fn emby_watch_history_scan_restore(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("emby.watchHistoryScanRestore", args)
    }
    fn emby_writeback_clear_finished(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("emby.writebackClearFinished", args)
    }
    fn emby_writeback_retry(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("emby.writebackRetry", args)
    }
    fn emby_writeback_status(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("emby.writebackStatus", args)
    }

    // ---- 账号与线路 · account.* (21 条) ----
    fn account_batch_add_servers(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("account.batchAddServers", args)
    }
    fn account_batch_parse(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("account.batchParse", args)
    }
    fn account_clear_account_icon(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("account.clearAccountIcon", args)
    }
    fn account_get_cross_server_resume(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("account.getCrossServerResume", args)
    }
    fn account_icon(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("account.icon", args)
    }
    fn account_list_accounts(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("account.listAccounts", args)
    }
    fn account_parse_deep_link(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("account.parseDeepLink", args)
    }
    fn account_probe_accounts(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("account.probeAccounts", args)
    }
    fn account_probe_line(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("account.probeLine", args)
    }
    fn account_probe_lines(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("account.probeLines", args)
    }
    fn account_remove_account(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("account.removeAccount", args)
    }
    fn account_reorder_accounts(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("account.reorderAccounts", args)
    }
    fn account_set_account_icon_file(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("account.setAccountIconFile", args)
    }
    fn account_set_active_line(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("account.setActiveLine", args)
    }
    fn account_set_active_server(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("account.setActiveServer", args)
    }
    fn account_set_cross_server_resume(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("account.setCrossServerResume", args)
    }
    fn account_set_lines(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("account.setLines", args)
    }
    fn account_startup_deep_link(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("account.startupDeepLink", args)
    }
    fn account_sync_lines(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("account.syncLines", args)
    }
    fn account_test_connection(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("account.testConnection", args)
    }
    fn account_update_account(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("account.updateAccount", args)
    }

    // ---- 播放器 · player.* (66 条) ----
    fn player_add_subtitle(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("player.addSubtitle", args)
    }
    fn player_chapter_info(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("player.chapterInfo", args)
    }
    fn player_get_mpv_conf(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("player.getMpvConf", args)
    }
    fn player_get_playback_prefs(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("player.getPlaybackPrefs", args)
    }
    fn player_get_screenshot_dir(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("player.getScreenshotDir", args)
    }
    fn player_get_skip_range(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("player.getSkipRange", args)
    }
    fn player_mpv_command(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("player.mpvCommand", args)
    }
    fn player_mpv_get(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("player.mpvGet", args)
    }
    fn player_mpv_set(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("player.mpvSet", args)
    }
    fn player_opts(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("player.opts", args)
    }
    fn player_play(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("player.play", args)
    }
    fn player_play_external(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("player.playExternal", args)
    }
    fn player_play_local(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("player.playLocal", args)
    }
    fn player_play_url(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("player.playUrl", args)
    }
    fn player_screenshot(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("player.screenshot", args)
    }
    fn player_seek(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("player.seek", args)
    }
    fn player_set_aspect_ratio(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("player.setAspectRatio", args)
    }
    fn player_set_audio_delay(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("player.setAudioDelay", args)
    }
    fn player_set_hwdec(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("player.setHwdec", args)
    }
    fn player_set_mpv_conf(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("player.setMpvConf", args)
    }
    fn player_set_mute(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("player.setMute", args)
    }
    fn player_set_pause(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("player.setPause", args)
    }
    fn player_danmaku_set(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("player.danmakuSet", args)
    }
    fn player_set_danmaku_enabled(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("player.setDanmakuEnabled", args)
    }
    fn player_set_danmaku_style(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("player.setDanmakuStyle", args)
    }
    fn player_get_danmaku_style(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("player.getDanmakuStyle", args)
    }
    fn player_danmaku_layout(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("player.danmakuLayout", args)
    }
    fn player_danmaku_heatmap(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("player.danmakuHeatmap", args)
    }
    fn player_set_playback_prefs(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("player.setPlaybackPrefs", args)
    }
    fn player_set_screenshot_dir(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("player.setScreenshotDir", args)
    }
    fn player_set_secondary_sub(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("player.setSecondarySub", args)
    }
    fn player_set_secondary_sub_opts(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("player.setSecondarySubOpts", args)
    }
    fn player_set_shader_level(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("player.setShaderLevel", args)
    }
    fn player_set_skip_range(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("player.setSkipRange", args)
    }
    fn player_set_speed(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("player.setSpeed", args)
    }
    fn player_set_sub_delay(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("player.setSubDelay", args)
    }
    fn player_set_sub_style(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("player.setSubStyle", args)
    }
    fn player_get_sub_style(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("player.getSubStyle", args)
    }
    fn player_interp_levels(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("player.interpLevels", args)
    }
    fn player_set_interp_level(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("player.setInterpLevel", args)
    }
    fn player_interp_install(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("player.interpInstall", args)
    }
    fn player_set_track(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("player.setTrack", args)
    }
    fn player_set_track_regexes(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("player.setTrackRegexes", args)
    }
    fn player_set_volume(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("player.setVolume", args)
    }
    fn player_shader_levels(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("player.shaderLevels", args)
    }
    fn player_arnet_state(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("player.arnetState", args)
    }
    fn player_arnet_prepare(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("player.arnetPrepare", args)
    }
    fn player_arnet_remove(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("player.arnetRemove", args)
    }
    fn player_status(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("player.status", args)
    }
    fn player_stop_playback(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("player.stopPlayback", args)
    }
    fn player_take_pending(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("player.takePending", args)
    }
    fn player_thumbnail(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("player.thumbnail", args)
    }
    fn player_tracks(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("player.tracks", args)
    }
    fn player_translate_subtitle(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("player.translateSubtitle", args)
    }
    fn player_cancel_translate(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("player.cancelTranslate", args)
    }
    fn player_translate_status(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("player.translateStatus", args)
    }
    fn player_restyle_translated_sub(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("player.restyleTranslatedSub", args)
    }
    fn player_export_translated_sub(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("player.exportTranslatedSub", args)
    }
    fn player_open_translated_sub_folder(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("player.openTranslatedSubFolder", args)
    }
    fn player_asr_translate(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("player.asrTranslate", args)
    }
    fn player_cancel_asr_translate(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("player.cancelAsrTranslate", args)
    }
    fn player_asr_translate_status(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("player.asrTranslateStatus", args)
    }
    fn player_validate_track_regex(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("player.validateTrackRegex", args)
    }
    fn player_window_close(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("player.windowClose", args)
    }
    fn player_window_open(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("player.windowOpen", args)
    }
    fn player_report_external_state(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("player.reportExternalState", args)
    }

    // ---- 媒体源与数据源 · source.* (30 条) ----
    fn source_current_source(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("source.currentSource", args)
    }
    fn source_list_dir(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("source.listDir", args)
    }
    fn source_login(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("source.login", args)
    }
    fn source_form_schema(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("source.formSchema", args)
    }
    fn source_play(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("source.play", args)
    }
    fn source_search(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("source.search", args)
    }
    fn source_watchdog(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("source.watchdog", args)
    }
    fn source_caps(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("source.caps", args)
    }
    fn source_home(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("source.home", args)
    }
    fn source_category(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("source.category", args)
    }
    fn source_search_items(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("source.searchItems", args)
    }
    fn source_person(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("source.person", args)
    }
    fn source_detail(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("source.detail", args)
    }
    fn source_play_item(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("source.playItem", args)
    }
    fn source_continue_watching(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("source.continueWatching", args)
    }
    fn source_create_sources(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("source.createSources", args)
    }
    fn source_add_sources(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("source.addSources", args)
    }
    fn source_set_aggregate(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("source.setAggregate", args)
    }
    fn source_set_host(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("source.setHost", args)
    }
    fn source_remove_group(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("source.removeGroup", args)
    }
    fn source_server_menus(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("source.serverMenus", args)
    }
    fn source_run_command(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("source.runCommand", args)
    }
    fn source_aggregate_search(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("source.aggregateSearch", args)
    }
    fn source_switch_candidates(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("source.switchCandidates", args)
    }
    fn source_check_all(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("source.checkAll", args)
    }
    fn source_set_favorite(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("source.setFavorite", args)
    }
    fn source_is_favorite(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("source.isFavorite", args)
    }
    fn source_favorites(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("source.favorites", args)
    }
    fn source_history(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("source.history", args)
    }
    fn source_link_switch(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("source.linkSwitch", args)
    }

    // ---- 弹幕 · danmaku.* (17 条) ----
    fn danmaku_auto_load(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("danmaku.autoLoad", args)
    }
    fn danmaku_cache_clear(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("danmaku.cacheClear", args)
    }
    fn danmaku_cache_size(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("danmaku.cacheSize", args)
    }
    fn danmaku_episodes(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("danmaku.episodes", args)
    }
    fn danmaku_filter(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("danmaku.filter", args)
    }
    fn danmaku_get_danmaku_config(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("danmaku.getDanmakuConfig", args)
    }
    fn danmaku_get_official_danmaku(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("danmaku.getOfficialDanmaku", args)
    }
    fn danmaku_import_blocklist(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("danmaku.importBlocklist", args)
    }
    fn danmaku_load(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("danmaku.load", args)
    }
    fn danmaku_load_local(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("danmaku.loadLocal", args)
    }
    fn danmaku_match(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("danmaku.match", args)
    }
    fn danmaku_last_match(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("danmaku.lastMatch", args)
    }
    fn danmaku_min_auto_score(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("danmaku.minAutoScore", args)
    }
    fn danmaku_search(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("danmaku.search", args)
    }
    fn danmaku_set_danmaku_config(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("danmaku.setDanmakuConfig", args)
    }
    fn danmaku_get_blockwords(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("danmaku.getBlockwords", args)
    }
    fn danmaku_set_blockwords(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("danmaku.setBlockwords", args)
    }

    // ---- 下载 · download.* (9 条) ----
    fn download_and_apply_update(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("download.andApplyUpdate", args)
    }
    fn download_clear_completed(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("download.clearCompleted", args)
    }
    fn download_enqueue(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("download.enqueue", args)
    }
    fn download_enqueue_season(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("download.enqueueSeason", args)
    }
    fn download_list(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("download.list", args)
    }
    fn download_pause(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("download.pause", args)
    }
    fn download_remove(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("download.remove", args)
    }
    fn download_resume(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("download.resume", args)
    }
    fn download_set_threads(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("download.setThreads", args)
    }

    // ---- 设置与偏好 · prefs.* (40 条) ----
    fn prefs_apply_prefs(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("prefs.applyPrefs", args)
    }
    fn prefs_cf_proxy_disable(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("prefs.cfProxyDisable", args)
    }
    fn prefs_cf_proxy_enable(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("prefs.cfProxyEnable", args)
    }
    fn prefs_cf_proxy_status(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("prefs.cfProxyStatus", args)
    }
    fn prefs_cf_speed_test(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("prefs.cfSpeedTest", args)
    }
    fn prefs_config_export_qr(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("prefs.configExportQr", args)
    }
    fn prefs_config_import_qr(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("prefs.configImportQr", args)
    }
    fn prefs_backup_export(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("prefs.backupExport", args)
    }
    fn prefs_backup_import(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("prefs.backupImport", args)
    }
    fn prefs_backup_preview(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("prefs.backupPreview", args)
    }
    fn prefs_get_home_settings(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("prefs.getHomeSettings", args)
    }
    fn prefs_get_prefetch_settings(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("prefs.getPrefetchSettings", args)
    }
    fn prefs_get_prefs(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("prefs.getPrefs", args)
    }
    fn prefs_get_preload_settings(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("prefs.getPreloadSettings", args)
    }
    fn prefs_get_proxy(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("prefs.getProxy", args)
    }
    fn prefs_get_update_settings(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("prefs.getUpdateSettings", args)
    }
    fn prefs_get_writeback_settings(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("prefs.getWritebackSettings", args)
    }
    fn prefs_icon_library(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("prefs.iconLibrary", args)
    }
    fn prefs_set_icon_sources(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("prefs.setIconSources", args)
    }
    fn prefs_preload_cancel(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("prefs.preloadCancel", args)
    }
    fn prefs_preload_item(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("prefs.preloadItem", args)
    }
    fn prefs_set_detail_blur(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("prefs.setDetailBlur", args)
    }
    fn prefs_set_home_settings(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("prefs.setHomeSettings", args)
    }
    fn prefs_set_prefetch_settings(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("prefs.setPrefetchSettings", args)
    }
    fn prefs_set_prefs(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("prefs.setPrefs", args)
    }
    fn prefs_push_search(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("prefs.pushSearch", args)
    }
    fn prefs_set_preload_settings(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("prefs.setPreloadSettings", args)
    }
    fn prefs_set_proxy(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("prefs.setProxy", args)
    }
    fn prefs_set_update_settings(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("prefs.setUpdateSettings", args)
    }
    fn prefs_set_writeback_settings(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("prefs.setWritebackSettings", args)
    }
    fn prefs_get_ai_translate(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("prefs.getAiTranslate", args)
    }
    fn prefs_set_ai_translate(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("prefs.setAiTranslate", args)
    }
    fn prefs_test_ai_translate(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("prefs.testAiTranslate", args)
    }
    fn prefs_get_asr(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("prefs.getAsr", args)
    }
    fn prefs_set_asr(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("prefs.setAsr", args)
    }
    fn prefs_probe_asr_hardware(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("prefs.probeAsrHardware", args)
    }
    fn prefs_download_asr_engine(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("prefs.downloadAsrEngine", args)
    }
    fn prefs_download_asr_model(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("prefs.downloadAsrModel", args)
    }
    fn prefs_delete_asr_model(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("prefs.deleteAsrModel", args)
    }
    fn prefs_purge_legacy_whisper_models(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("prefs.purgeLegacyWhisperModels", args)
    }

    // ---- 系统 · system.* (20 条) ----
    fn system_cache_size(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("system.cacheSize", args)
    }
    fn system_cancel_update(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("system.cancelUpdate", args)
    }
    fn system_capabilities(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("system.capabilities", args)
    }
    fn system_check_update(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("system.checkUpdate", args)
    }
    fn system_clear_cache(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("system.clearCache", args)
    }
    fn system_data_paths(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("system.dataPaths", args)
    }
    fn system_download_update(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("system.downloadUpdate", args)
    }
    fn system_export_diagnostics(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("system.exportDiagnostics", args)
    }
    fn system_install_update(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("system.installUpdate", args)
    }
    fn system_send_report(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("system.sendReport", args)
    }
    fn system_open_data_dir(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("system.openDataDir", args)
    }
    fn system_shortcut_status(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("system.shortcutStatus", args)
    }
    fn system_make_shortcut(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("system.makeShortcut", args)
    }
    fn system_pick_directory(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("system.pickDirectory", args)
    }
    fn system_pick_file(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("system.pickFile", args)
    }
    fn system_pick_local_folder(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("system.pickLocalFolder", args)
    }
    fn system_ping(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("system.ping", args)
    }
    fn system_update_progress(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("system.updateProgress", args)
    }
    fn system_afdian_sponsor_url(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("system.afdianSponsorUrl", args)
    }
    fn system_afdian_verify(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("system.afdianVerify", args)
    }

    // ---- 手机扫码遥控(电视端) · companion.* (4 条) ----
    fn companion_start(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("companion.start", args)
    }
    fn companion_status(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("companion.status", args)
    }
    fn companion_set_enabled(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("companion.setEnabled", args)
    }
    fn companion_set_now_playing(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("companion.setNowPlaying", args)
    }

    // ---- 同步账号与追剧日历 · sync.* (30 条) ----
    fn sync_trakt_account(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("sync.traktAccount", args)
    }
    fn sync_trakt_device_code(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("sync.traktDeviceCode", args)
    }
    fn sync_trakt_poll(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("sync.traktPoll", args)
    }
    fn sync_trakt_logout(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("sync.traktLogout", args)
    }
    fn sync_trakt_calendar(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("sync.traktCalendar", args)
    }
    fn sync_ducklog_account(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("sync.ducklogAccount", args)
    }
    fn sync_ducklog_device_code(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("sync.ducklogDeviceCode", args)
    }
    fn sync_ducklog_poll(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("sync.ducklogPoll", args)
    }
    fn sync_ducklog_logout(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("sync.ducklogLogout", args)
    }
    fn sync_ducklog_calendar(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("sync.ducklogCalendar", args)
    }
    fn sync_migrate_trakt_to_ducklog(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("sync.migrateTraktToDucklog", args)
    }
    fn sync_bangumi_account(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("sync.bangumiAccount", args)
    }
    fn sync_bangumi_authorize_url(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("sync.bangumiAuthorizeUrl", args)
    }
    fn sync_bangumi_exchange(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("sync.bangumiExchange", args)
    }
    fn sync_bangumi_login_token(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("sync.bangumiLoginToken", args)
    }
    fn sync_bangumi_logout(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("sync.bangumiLogout", args)
    }
    fn sync_bangumi_summary(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("sync.bangumiSummary", args)
    }
    fn sync_bangumi_calendar(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("sync.bangumiCalendar", args)
    }
    fn sync_calendar_library(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("sync.calendarLibrary", args)
    }
    fn sync_calendar_due(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("sync.calendarDue", args)
    }
    fn sync_webdav_get_config(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("sync.webdavGetConfig", args)
    }
    fn sync_webdav_set_config(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("sync.webdavSetConfig", args)
    }
    fn sync_webdav_test(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("sync.webdavTest", args)
    }
    fn sync_webdav_resolve_initial(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("sync.webdavResolveInitial", args)
    }
    fn sync_webdav_sync_now(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("sync.webdavSyncNow", args)
    }
    fn sync_webdav_status(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("sync.webdavStatus", args)
    }
    fn sync_webdav_change_passphrase(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("sync.webdavChangePassphrase", args)
    }
    fn sync_webdav_disable(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("sync.webdavDisable", args)
    }
    fn sync_webdav_disconnect(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("sync.webdavDisconnect", args)
    }
    fn sync_webdav_reset_backoff(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("sync.webdavResetBackoff", args)
    }

    // ---- 插件 · plugin.* (61 条) ----
    fn plugin_list(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("plugin.list", args)
    }
    fn plugin_pending_restart(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("plugin.pendingRestart", args)
    }
    fn plugin_inspect(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("plugin.inspect", args)
    }
    fn plugin_install_file(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("plugin.installFile", args)
    }
    fn plugin_install_from_repo(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("plugin.installFromRepo", args)
    }
    fn plugin_uninstall(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("plugin.uninstall", args)
    }
    fn plugin_cancel_uninstall(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("plugin.cancelUninstall", args)
    }
    fn plugin_set_enabled(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("plugin.setEnabled", args)
    }
    fn plugin_disable_all(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("plugin.disableAll", args)
    }
    fn plugin_restore_all(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("plugin.restoreAll", args)
    }
    fn plugin_rollback(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("plugin.rollback", args)
    }
    fn plugin_set_locked(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("plugin.setLocked", args)
    }
    fn plugin_skip_version(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("plugin.skipVersion", args)
    }
    fn plugin_detail(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("plugin.detail", args)
    }
    fn plugin_set_setting(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("plugin.setSetting", args)
    }
    fn plugin_clear_data(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("plugin.clearData", args)
    }
    fn plugin_error_detail(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("plugin.errorDetail", args)
    }
    fn plugin_market(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("plugin.market", args)
    }
    fn plugin_repos(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("plugin.repos", args)
    }
    fn plugin_add_repo(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("plugin.addRepo", args)
    }
    fn plugin_remove_repo(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("plugin.removeRepo", args)
    }
    fn plugin_set_github_prefix(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("plugin.setGithubPrefix", args)
    }
    fn plugin_set_auto_update(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("plugin.setAutoUpdate", args)
    }
    fn plugin_updates(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("plugin.updates", args)
    }
    fn plugin_update_all(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("plugin.updateAll", args)
    }
    fn plugin_takeovers(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("plugin.takeovers", args)
    }
    fn plugin_set_takeover(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("plugin.setTakeover", args)
    }
    fn plugin_dev_load(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("plugin.devLoad", args)
    }
    fn plugin_dev_unload(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("plugin.devUnload", args)
    }
    fn plugin_dev_list(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("plugin.devList", args)
    }
    fn plugin_set_capabilities(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("plugin.setCapabilities", args)
    }
    fn plugin_app_event(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("plugin.appEvent", args)
    }
    fn plugin_anchors(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("plugin.anchors", args)
    }
    fn plugin_settings_sections(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("plugin.settingsSections", args)
    }
    fn sync_trakt_request(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("sync.traktRequest", args)
    }
    fn sync_bangumi_request(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("sync.bangumiRequest", args)
    }
    fn sync_ducklog_request(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("sync.ducklogRequest", args)
    }
    fn player_get_subtitle_text(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("player.getSubtitleText", args)
    }
    fn plugin_set_env(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("plugin.setEnv", args)
    }
    fn plugin_shell_result(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("plugin.shellResult", args)
    }
    fn plugin_themes(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("plugin.themes", args)
    }
    fn plugin_active_theme(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("plugin.activeTheme", args)
    }
    fn plugin_set_active_theme(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("plugin.setActiveTheme", args)
    }
    fn plugin_theme_failed(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("plugin.themeFailed", args)
    }
    fn plugin_wallpapers(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("plugin.wallpapers", args)
    }
    fn plugin_active_wallpaper(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("plugin.activeWallpaper", args)
    }
    fn plugin_initial_wallpaper(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("plugin.initialWallpaper", args)
    }
    fn plugin_set_active_wallpaper(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("plugin.setActiveWallpaper", args)
    }
    fn plugin_player_surfaces(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("plugin.playerSurfaces", args)
    }
    fn plugin_sidebar(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("plugin.sidebar", args)
    }
    fn plugin_home_sections(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("plugin.homeSections", args)
    }
    fn plugin_home_items(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("plugin.homeItems", args)
    }
    fn plugin_page_takeovers(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("plugin.pageTakeovers", args)
    }
    fn plugin_search_actions(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("plugin.searchActions", args)
    }
    fn plugin_back_request(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("plugin.backRequest", args)
    }
    fn plugin_player_key(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("plugin.playerKey", args)
    }
    fn plugin_set_cookies(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("plugin.setCookies", args)
    }
    fn plugin_ui_mount(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("plugin.ui.mount", args)
    }
    fn plugin_ui_unmount(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("plugin.ui.unmount", args)
    }
    fn plugin_ui_event(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("plugin.ui.event", args)
    }
    fn plugin_ui_viewport(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("plugin.ui.viewport", args)
    }

    // ---- UHD 原生流媒体 · uhd.* (36 条) ----
    fn uhd_login(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("uhd.login", args)
    }
    fn uhd_login_code(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("uhd.loginCode", args)
    }
    fn uhd_build_authorize_url(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("uhd.buildAuthorizeUrl", args)
    }
    fn uhd_logout(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("uhd.logout", args)
    }
    fn uhd_traffic(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("uhd.traffic", args)
    }
    fn uhd_subscription(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("uhd.subscription", args)
    }
    fn uhd_get_library_prefs(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("uhd.getLibraryPrefs", args)
    }
    fn uhd_set_library_prefs(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("uhd.setLibraryPrefs", args)
    }
    fn uhd_hot(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("uhd.hot", args)
    }
    fn uhd_calendar_days(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("uhd.calendarDays", args)
    }
    fn uhd_calendar_items(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("uhd.calendarItems", args)
    }
    fn uhd_speed_test_network_info(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("uhd.speedTestNetworkInfo", args)
    }
    fn uhd_speed_test_run(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("uhd.speedTestRun", args)
    }
    fn uhd_watch_party_create(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("uhd.watchPartyCreate", args)
    }
    fn uhd_watch_party_join(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("uhd.watchPartyJoin", args)
    }
    fn uhd_watch_party_status(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("uhd.watchPartyStatus", args)
    }
    fn uhd_watch_party_control(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("uhd.watchPartyControl", args)
    }
    fn uhd_watch_party_leave(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("uhd.watchPartyLeave", args)
    }
    fn uhd_watch_party_kick(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("uhd.watchPartyKick", args)
    }
    fn uhd_watch_party_set_locked(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("uhd.watchPartySetLocked", args)
    }
    fn uhd_watch_party_transfer_host(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("uhd.watchPartyTransferHost", args)
    }
    fn uhd_watch_party_close(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("uhd.watchPartyClose", args)
    }
    fn uhd_team_set_api_key(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("uhd.teamSetApiKey", args)
    }
    fn uhd_team_has_api_key(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("uhd.teamHasApiKey", args)
    }
    fn uhd_team_overview(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("uhd.teamOverview", args)
    }
    fn uhd_team_update_settings(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("uhd.teamUpdateSettings", args)
    }
    fn uhd_team_collections(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("uhd.teamCollections", args)
    }
    fn uhd_team_upload_collection_cover(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("uhd.teamUploadCollectionCover", args)
    }
    fn uhd_team_delete_collection_cover(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("uhd.teamDeleteCollectionCover", args)
    }
    fn uhd_team_members(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("uhd.teamMembers", args)
    }
    fn uhd_team_create_member(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("uhd.teamCreateMember", args)
    }
    fn uhd_team_get_member(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("uhd.teamGetMember", args)
    }
    fn uhd_team_update_member(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("uhd.teamUpdateMember", args)
    }
    fn uhd_team_delete_member(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("uhd.teamDeleteMember", args)
    }
    fn uhd_team_set_member_password(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("uhd.teamSetMemberPassword", args)
    }
    fn uhd_team_set_member_traffic(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("uhd.teamSetMemberTraffic", args)
    }

    // ---- 内置 Mihomo 代理内核 · mihomo.* (4 条) ----
    fn mihomo_start(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("mihomo.start", args)
    }
    fn mihomo_stop(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("mihomo.stop", args)
    }
    fn mihomo_status(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("mihomo.status", args)
    }
    fn mihomo_logs(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("mihomo.logs", args)
    }

    // ---- 本地与网盘刮削 · localmedia.* (13 条) ----
    fn localmedia_get_settings(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("localmedia.getSettings", args)
    }
    fn localmedia_set_settings(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("localmedia.setSettings", args)
    }
    fn localmedia_get_source_config(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("localmedia.getSourceConfig", args)
    }
    fn localmedia_set_source_config(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("localmedia.setSourceConfig", args)
    }
    fn localmedia_scan(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("localmedia.scan", args)
    }
    fn localmedia_cancel_scan(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("localmedia.cancelScan", args)
    }
    fn localmedia_scan_status(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("localmedia.scanStatus", args)
    }
    fn localmedia_unmatched(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("localmedia.unmatched", args)
    }
    fn localmedia_ai_recognize_unmatched(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("localmedia.aiRecognizeUnmatched", args)
    }
    fn localmedia_search_match(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("localmedia.searchMatch", args)
    }
    fn localmedia_apply_match(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("localmedia.applyMatch", args)
    }
    fn localmedia_report_media_info(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("localmedia.reportMediaInfo", args)
    }
    fn localmedia_refresh_rules(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("localmedia.refreshRules", args)
    }

    // ---- 网盘接入 · clouddrive.* (11 条) ----
    fn clouddrive_list_drivers(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("clouddrive.listDrivers", args)
    }
    fn clouddrive_start_qr(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("clouddrive.startQR", args)
    }
    fn clouddrive_poll_qr(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("clouddrive.pollQR", args)
    }
    fn clouddrive_cancel_qr(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("clouddrive.cancelQR", args)
    }
    fn clouddrive_login_password(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("clouddrive.loginPassword", args)
    }
    fn clouddrive_send_sms(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("clouddrive.sendSMS", args)
    }
    fn clouddrive_login_sms(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("clouddrive.loginSMS", args)
    }
    fn clouddrive_login_cookie(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("clouddrive.loginCookie", args)
    }
    fn clouddrive_login_token(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("clouddrive.loginToken", args)
    }
    fn clouddrive_list_spaces(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("clouddrive.listSpaces", args)
    }
    fn clouddrive_set_space(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("clouddrive.setSpace", args)
    }

    // ---- 在线字幕 · subtitles.* (9 条) ----
    fn subtitles_search(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("subtitles.search", args)
    }
    fn subtitles_expand(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("subtitles.expand", args)
    }
    fn subtitles_download(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("subtitles.download", args)
    }
    fn subtitles_begin_verify(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("subtitles.beginVerify", args)
    }
    fn subtitles_verify_challenge(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("subtitles.verifyChallenge", args)
    }
    fn subtitles_get_config(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("subtitles.getConfig", args)
    }
    fn subtitles_set_config(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("subtitles.setConfig", args)
    }
    fn subtitles_cleanup(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("subtitles.cleanup", args)
    }
    fn subtitles_suggest_zh(&self, args: Value) -> Result<Value, Self::Error> {
        self.call("subtitles.suggestZh", args)
    }
}
