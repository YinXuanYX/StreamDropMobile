### What's new

- **Much faster audio.** Audio now uses the same parallel downloader as video. A 10-minute track saved in about 2 seconds on a test phone, down from about 46.
- **Faster video.** Downloads add connections while they help, and split ranges that stall. 1080p downloads were about 1.8x faster in a small test on mobile data.
- **Downloads survive dropped connections.** A short outage no longer restarts a download, and closing the app resumes from the saved bytes.
- **Fewer YouTube failures.** The app replaces access tokens that YouTube refuses partway through a large file.
