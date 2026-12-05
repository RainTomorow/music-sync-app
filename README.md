# Music Sync for Android

Two-way sync between the phone's music folder (internal storage or an SD-card folder) and a Raspberry Pi over SFTP.
Push, pull or merge; deletions and moves are detected from the previous sync, conflicts and deletions are confirmed on screen.

Companion projects: [music-sync](https://github.com/RainTomorow/music-sync) (Pi dashboard and tagger) and
[music-sync-windows](https://github.com/RainTomorow/music-sync-windows) (the same sync for Windows).

## Setup

1. Install `MusicSync.apk` from the [latest release](https://github.com/RainTomorow/music-sync-app/releases/tag/latest).
2. Open **Pi Connection Settings** and enter the Pi's address, SSH port and user.
3. The app creates its own SSH key on first start; nothing is stored as a password. Tap **Copy key** and add that
   line to `~/.ssh/authorized_keys` of the same user on the Pi.
4. Tap **Save & test connection**. The first time, the app shows the Pi's host key fingerprint. Compare it with
   `ssh-keygen -lf /etc/ssh/ssh_host_ed25519_key.pub` on the Pi and tap **Trust and retry**.

If the Pi's identity ever changes, the app refuses to connect. After reinstalling the Pi, use **Forget** in the
settings and confirm the new fingerprint.

Music is synced with the `Music` folder in the user's home directory on the Pi.
