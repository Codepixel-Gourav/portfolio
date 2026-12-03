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
