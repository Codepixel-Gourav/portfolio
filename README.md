# Portfolio
Full Stack Software Developer | Java &amp; Spring Boot Specialist | Building scalable backend systems and high-performance modern web architectures.

## Meta Instagram connection (initial OAuth setup)

The app has an admin-only `GET /api/admin/meta/connect` endpoint that starts Facebook Login for Business using the Meta configuration ID. Meta returns to `GET /auth/meta/callback`; the backend validates the session state, exchanges the authorization code server-to-server, fetches the connected business and Instagram account IDs, then stores the access token encrypted with AES-256-GCM in PostgreSQL. The token is never returned to the browser or written to application logs.

Before deploying this integration, add these environment variables in the Render web service:

- `META_APP_ID` — Meta app ID.
- `META_APP_SECRET` — Meta app secret; keep this in Render's secret environment variables only.
- `META_CONFIG_ID` — the Instagram-compatible Facebook Login for Business configuration ID.
- `META_REDIRECT_URI` — `https://portfolio-ic6d.onrender.com/auth/meta/callback` (register this exact HTTPS URL in the Meta app configuration after deployment).
- `META_TOKEN_ENCRYPTION_KEY` — a base64-encoded random 32-byte key, separate from the Meta app secret. Generate one in Windows PowerShell with: `$keyBytes = New-Object byte[] 32; [Security.Cryptography.RandomNumberGenerator]::Create().GetBytes($keyBytes); [Convert]::ToBase64String($keyBytes)`. Keep a secure backup; losing it makes the stored token unreadable.
- `META_GRAPH_VERSION` — optional Graph API version; defaults to `v27.0`.

Once deployed and configured, sign in to the portfolio admin and visit `/api/admin/meta/connect` to start the connection. This only connects the Instagram business account; it does not publish posts, reply to DMs/comments, create ads, or spend money. Keep the Meta app in Development mode for initial testing. Add the relevant webhook and review work before enabling those automations or connecting outside testers.

## Social Studio (Instagram content publishing)

The admin page at /social-admin.html shows the Instagram connection and post queue. It is protected by the existing admin session. Daily post generation stays off by default. When enabled, the scheduler prepares two evergreen engineering posts per day at 11:00 and 19:00 Asia/Kolkata time and maintains a seven-day horizon. Every post starts in `PENDING_APPROVAL`; the Telegram bot sends the branded image, caption and scheduled time with **Approve & schedule** and **Reject** buttons. Only an approval callback from the configured Telegram owner account changes a post to `APPROVED`. The Instagram scheduler publishes an approved post only at its scheduled time. Unapproved posts expire; disabling the schedule cancels pending generated posts and approved scheduled posts. Dashboard actions cannot bypass Telegram approval.

Configure these Render environment variables before turning on daily post approvals:

- `TELEGRAM_BOT_TOKEN`: token from Telegram's official BotFather for a bot you control.
- `TELEGRAM_CHAT_ID`: your private chat ID with that bot. Start the bot once before enabling the schedule.
- `TELEGRAM_ADMIN_USER_ID`: your Telegram numeric user ID. Only this account can approve or reject posts.
- `TELEGRAM_WEBHOOK_SECRET`: a random 32+ character value using letters, digits, `_` or `-`. The app registers the Telegram webhook on startup and validates its secret header.
- `TELEGRAM_SITE_URL`: optional; defaults to `https://portfolio-ic6d.onrender.com`.

Keep the bot token and webhook secret only in Render environment settings; never commit or paste them into chat. The Telegram bot API webhook is set to `/webhooks/telegram/instagram` automatically once these values are present.

The initial content library is curated evergreen copy, not live technology news or AI-generated copy. No separate AI provider key is required. One-off content submitted in Social Studio also goes to Telegram for approval.

### Motion-UI Reels

When `GITHUB_REEL_TOKEN` is configured, creating a Reel draft generates an 8-10 beat topic-specific storyboard with Gemini and dispatches `.github/workflows/render-reel.yml`. Set `GEMINI_API_KEY` to use the `gemini-2.5-flash` storyboard generator; without it, the app builds a fallback from the supplied title, heading, subheading, and caption. The workflow renders animated 1080x1920 scenes with Playwright, generates neural narration with `edge-tts` (falling back to gTTS and then `espeak-ng`), and uploads the finished MP4. Without the token, Reel generation continues through the app's local renderer.

Configure `GITHUB_REEL_TOKEN` in Render with Actions write access to this repository. Optionally set `GITHUB_REEL_REPOSITORY` (`Codepixel-Gourav/portfolio` by default) and `GITHUB_REEL_REF` (`main` by default). Set `REEL_RENDER_SECRET` both in Render and as a GitHub Actions repository secret with the same random value; the upload endpoint requires this secret in the `X-Reel-Secret` header and accepts MP4 files up to 100 MB. After upload, the app sends the Reel preview and approval buttons through the configured Telegram bot.

## Instagram DMs and comments

The app has a signed Instagram webhook at https://portfolio-ic6d.onrender.com/webhooks/meta/instagram. Add a strong random META_WEBHOOK_VERIFY_TOKEN secret in Render, deploy/restart, then configure this callback and verify token in Meta Developer Webhooks and subscribe the app to the supported Instagram messages and comments fields. Meta permission review and app-mode restrictions still apply. The webhook validates Meta's HMAC signature, deduplicates event ids, sends rule-based replies from the stated SystemCraft service catalog, avoids quoting prices or promises, and marks failures for provider retry. These responses are rule-based rather than an LLM; the dashboard reports that subscriptions are still needed.

## Ads

The initial Instagram connection did not include an ad account. The app does not create, schedule or launch ads. Connect the intended ad account first, then implement and review the Marketing API campaign path with a mandatory per-campaign approval and explicit INR budget cap before any launch. The existing ads_management permission alone does not launch an ad or spend money.
