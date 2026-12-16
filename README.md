# MuseSwarm v16.0 — Multi-Agent Android & Local Intercom

- **Bounded 5-Slot LRU WebView Pool** + `androidx.webkit` `ProfileStore` (31 isolated persistent sessions, zero OOM crashes)
- **Real-Time File Intercommunication** via `@JavascriptInterface` (`SwarmBridge`), `FileBridge`, and `onShowFileChooser` auto-attach
- **Local HTTP Intercom Server** (`http://127.0.0.1:8765`) for live dashboard & Termux `curl` file exchange
- **GitHub Actions CI** with Gradle 8.7 & automatic keystore fallback
