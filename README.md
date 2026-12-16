# MuseSwarm v17.0 — Ultra-Polished Multi-Agent Android & Local Intercom

- **End-to-End `SwarmOrchestrator`**: Automated `PLANNING -> DISPATCHING (4-worker waves) -> AUDITING` pipeline
- **5-Slot Bounded LRU WebView Pool** + `androidx.webkit` `ProfileStore` (31 isolated persistent sessions, zero OOM)
- **Full-Stack Local Intercom (`http://127.0.0.1:8765`)**: Web Control Dashboard, 1-click `.zip` bundle export (`/api/files/zip`), remote swarm trigger (`/api/orchestrate`), and Termux `curl` file exchange
- **SSE + Fetch + XHR + Blob Interception** with `onShowFileChooser` zero-click auto-attachment to `MAIN_30B`
