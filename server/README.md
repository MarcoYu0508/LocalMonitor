# Local Monitor server

手機把 H.264 推到這台 Linux 的 MediaMTX。瀏覽器看即時畫面，錄影保留 24 小時。

預設畫質是 720p、20 fps、2 Mbps，一天大約 21 GB。App 裡的 1080p 是 4 Mbps，一天大約 43 GB。錄影目錄要有至少 30 GB 空位。

## 安裝

複製 `.env.example` 為 `.env`，填入 SSH 目標、區網網段與伺服器位址。`.env` 不會進版控。在這台 Windows 上，於 `server` 目錄執行：

```powershell
.\deploy.ps1
```

只更新觀看頁、不重啟串流時用 `.\deploy-web.ps1`。也可以把這個目錄放到 Linux 上，確認旁邊有 `.env` 後執行 `bash install.sh`。

腳本會下載 MediaMTX v1.22.1、建立 `localmonitor` 使用者、寫入 systemd，並印出發布密碼。重跑不會換掉已存在的密碼。密碼檔是 `/etc/local-monitor/publisher.pass`。

觀看頁是 `http://<LAN_IP>:8080`。iPhone 的 Safari 若只打位址，會改連同一個埠的 https，即時畫面走 WebRTC。頁面若停在純 http，Safari 不能建立 WebRTC，會改播 HLS，延遲較高。

若這台 Linux 已登入 Tailscale，安裝腳本會把 Tailscale IPv4 寫進 WebRTC 候選位址與觀看憑證。區網仍用 `LAN_IP`。人在外面時，觀看裝置先連上同一個 tailnet，再開 `https://<Tailscale IP>:8080`。不要開 Funnel，也不要在路由器轉發 8080。手機推流仍填 `LAN_IP`。

Tailscale 預設會讓 tailnet 流量繞過本機防火牆。請在 Tailscale 管理後台把這台機器的存取限制成觀看裝置只能連 `tcp:8080` 與 `udp:8189`。MediaMTX 仍只接受區網來源發布，也會拒絕來自 Tailscale 位址的 RTSP 與 API。

## 手機

1. 安裝 MobileCam debug APK。
2. 伺服器位址填 `.env` 的 `LAN_IP`，路徑 `phone`，帳號 `publisher`，密碼用上面印出的那組。
3. 允許相機、通知，並按「允許背景執行」，否則待機後系統會殺掉推流。
4. 按開始串流。狀態應變成「串流中」。開始當下的方向會被鎖住。
5. 關掉螢幕後，通知仍應顯示正在送出影像。

## 確認錄影

1. 瀏覽器開 `http://<LAN_IP>:8080`。還沒推流時即時區塊應寫「尚無串流」。推流後應出現畫面。
2. 至少等一分鐘，伺服器上應出現分段檔：

```bash
sudo ls -l /var/lib/local-monitor/recordings/phone
```

3. 在觀看頁選一分鐘前的時間播放。沒有影像時，回放 API 會回 404，頁面顯示沒有錄影，而不是一直轉圈。
4. 超過 24 小時的分段由 MediaMTX 刪除（`recordDeleteAfter: 24h`）。若要先確認刪除，可暫時把 `/etc/local-monitor/mediamtx.yml` 的 `recordDeleteAfter` 改成 `2m`，執行 `sudo systemctl restart local-monitor-mediamtx`，等兩分鐘後看舊檔是否消失，再改回 `24h` 並重啟。

手機與伺服器的時鐘要準。回放時間用瀏覽器所在電腦的時區。
