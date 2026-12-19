package emby

import "testing"

// 漏一个斜杠不该变成一句英文报错。
//
// 2026-09-21 报障:用户填 `https:host`(少了 `//`),壳看它不以 `https://` 开头,
// 又在前面拼了个 `http://` —— 发出去的是 `http://https:host/Users/AuthenticateByName`,
// 界面上显示「请求构造失败:parse …: invalid port ":host" after host」。
// 普通 Emby 就这么连不上了,而用户只是漏按了一下斜杠。
func TestNormServer(t *testing.T) {
	ok := []struct{ in, want string }{
		{"  https://a.test  ", "https://a.test"},
		{"https://a.test/", "https://a.test"},
		{"a.test:8096", "http://a.test:8096"},     // 没写协议 → 补 http
		{"a.test:443", "https://a.test"},          // 显式 :443 → 补 https 并去默认端口
		{"a.test:8443/emby/", "https://a.test:8443/emby"},
		{"http://a.test:80/emby", "http://a.test/emby"},
		{"https://A.TEST:443/emby/", "https://a.test/emby"},
		{"https:/a.test", "https://a.test"},       // 少一个斜杠
		{"https:a.test", "https://a.test"},        // 两个斜杠都没写
		{"HTTPS://a.test", "https://a.test"},      // 协议大写
		{"http://https:a.test", "https://a.test"}, // 壳补过一层:以里面那个为准
		{"http://https://a.test", "https://a.test"},
		{"https://a.test/emby/", "https://a.test/emby"},
		{"https://a.test//emby///", "https://a.test/emby"},
		{"https://a.test/emby/web/index.html#!/home", "https://a.test/emby"},
		{"https://a.test/emby/WEB/INDEX.HTML/", "https://a.test/emby"},
		{"https://a.test/web/index.html", "https://a.test"},
		{"https://a.test/web/", "https://a.test"},
		{"https://a.test/xxx/emby/web?foo=1#bar", "https://a.test/xxx/emby"},
		{"https://a.test/media?k=v#h", "https://a.test/media"},
		{"https://a.test/myweb", "https://a.test/myweb"},   // 边界对齐:不剥 /myweb
		{"https://a.test/https:x", "https://a.test/https:x"}, // 只剥开头,路径里的不动
		{"https://ada.6yhy.top/https://v1.uhdnow.com/", "https://ada.6yhy.top/https://v1.uhdnow.com"},
		{"https://fd.dirige.de5.net/http://emby.test:8096//", "https://fd.dirige.de5.net/http://emby.test:8096"},
		{"https://x1.remon.cyou/LM-4HDM7BM5ZW/https:///v1.uhdnow.com//emby/", "https://x1.remon.cyou/LM-4HDM7BM5ZW/https://v1.uhdnow.com/emby"},
	}
	for _, c := range ok {
		got, err := NormServer(c.in)
		if err != nil || got != c.want {
			t.Errorf("NormServer(%q) = %q, %v;想要 %q, nil", c.in, got, err, c.want)
		}
	}

	// 修不回来的要**报中文**,别让它拼成 URL 再由 url.Parse 吐英文
	for _, in := range []string{"", "   ", "https://", "http://a.test:端口"} {
		if got, err := NormServer(in); err == nil {
			t.Errorf("NormServer(%q) = %q,应该报错", in, got)
		}
	}
}

func TestBuildServerURL(t *testing.T) {
	cases := []struct {
		server, path, want string
	}{
		{"https://a.test", "", "https://a.test"},
		{"https://a.test/", "emby", "https://a.test/emby"},
		{"https://a.test", "/emby/", "https://a.test/emby"},
		{"https://a.test/emby", "/emby", "https://a.test/emby"},
		{"https://a.test/EMBY", "/emby/web/index.html#!/home", "https://a.test/EMBY"},
		{"https://a.test/xxx/emby", "/emby", "https://a.test/xxx/emby"},
		{"https://a.test/proxy", "//emby///web?foo=1#bar", "https://a.test/proxy/emby"},
		{"https://a.test/emby", "/web/index.html", "https://a.test/emby"},
		{"a.test:443", "media/", "https://a.test/media"},
		{"https://a.test/myemby", "/emby", "https://a.test/myemby/emby"},
		{"https://ada.6yhy.top", "https://v1.uhdnow.com", "https://ada.6yhy.top/https://v1.uhdnow.com"},
		{"https://ada.6yhy.top/https://v1.uhdnow.com", "https://v1.uhdnow.com", "https://ada.6yhy.top/https://v1.uhdnow.com"},
	}
	for _, c := range cases {
		if got := BuildServerURL(c.server, c.path); got != c.want {
			t.Errorf("BuildServerURL(%q, %q) = %q; 想要 %q", c.server, c.path, got, c.want)
		}
	}
}
