# Local Monitor

手機攝影機。Android 手機把畫面推到 Linux 上的 MediaMTX，瀏覽器看即時影像，並回放、下載過去 24 小時的錄影。區網用伺服器原本的位址，外網用 Tailscale 位址。

```
手機 (RTSP) → MediaMTX → 觀看頁
                 └─ 錄影 24 小時
```

| 目錄 | 內容 |
| --- | --- |
| `MobileCam` | Android 推流 App |
| `server` | MediaMTX 設定、觀看頁與安裝腳本 |

預設畫質是 720p、20 fps、2 Mbps，一天大約 21 GB。1080p 是 4 Mbps，一天大約 43 GB。錄影目錄要有至少 30 GB 空位。

## 伺服器

位址與區網網段寫在 `server/.env`，不進版控。複製 `server/.env.example` 再填。安裝步驟見 [server/README.md](server/README.md)。

在 `server` 目錄：

```powershell
.\deploy.ps1
```

只更新觀看頁、不中斷串流時用 `.\deploy-web.ps1`。

觀看頁是 `http://<LAN_IP>:8080`。iPhone 的 Safari 若只打位址，會改連同一個埠的 https，即時畫面走 WebRTC。頁面若停在純 http，Safari 不能建立 WebRTC，會改播 HLS，延遲較高。

伺服器若已登入 Tailscale，外面的裝置連上同一個 tailnet 後開 `https://<Tailscale IP>:8080`。不要開 Funnel。手機推流仍填 `LAN_IP`。

## 手機

用 Android Studio 開啟 `MobileCam`，裝上 debug APK。伺服器位址填 `.env` 的 `LAN_IP`，路徑 `phone`，帳號 `publisher`，密碼是安裝腳本印出的那組。允許相機、通知和背景執行，否則待機後系統會關掉推流。
