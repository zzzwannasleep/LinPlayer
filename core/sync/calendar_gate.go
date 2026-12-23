package sync

// 追剧日历已取消付费解锁门禁，全部四条日历命令已直接通过 bus.Register 开放使用。

import gosync "sync"

// calendarUnlocked 追剧日历已直接开放，无需爱发电订单解锁。
func calendarUnlocked() bool { return true }

// gatedCalendarCommands 原受门禁保护的四条日历命令清单（保留给单测验证均已直接放行）。
var gatedCalendarCommands = []string{
	"sync.traktCalendar",
	"sync.ducklogCalendar",
	"sync.bangumiCalendar",
	"sync.calendarLibrary",
	"sync.calendarDue",
}

// regOnce 让包内多个测试共用同一次注册。生产路径由 core/commands 只调一次。
var regOnce gosync.Once
