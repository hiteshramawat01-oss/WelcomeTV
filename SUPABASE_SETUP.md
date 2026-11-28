# Cloud sync with Supabase: setup

Cloud sync lets the Host app change a TV's welcome screen from anywhere. You don't have to be on the same
Wi-Fi as the TV. Same-Wi-Fi mode still works, and it's still the only mode in builds without the
settings below.

```
Host app ──HTTPS──▶ Supabase (Postgres + Auth) ◀──HTTPS── TV app (checks once a minute)
```

- **Host:** signs in with a code sent to their email. There's no password.
- **TV:** has no account. When cloud is turned on, it makes a random secret and registers itself. It
  then shows a 6-digit code in Host Mode › Cloud. The host enters that code in the Host app to add the TV.
- **Rules:** everything the apps are allowed to do is in one SQL file,
  `supabase/migrations/20261129000000_cloud_sync.sql`. Row-level security is on and the apps get no
  table access. They can only call those functions. A host only ever sees their own TVs.
- **Sync:** each save increases a version number. The TV asks "anything newer than version N?" and
  applies it. If you edit on the TV with the remote, the TV uploads that edit. If both sides changed,
  the Host app's version wins and the phone is asked to reload.

## 1. Create the database (5 minutes, once)

1. Open your project at [supabase.com/dashboard](https://supabase.com/dashboard). For a new project,
   pick the region nearest your properties, such as **Mumbai (ap-south-1)**.
2. Go to **SQL Editor › New query**. Paste all of `supabase/migrations/20261129000000_cloud_sync.sql`
   and click **Run**. It should say *Success. No rows returned*. You can run it again later, for
   example after an update to the file.

## 2. Turn on email-code sign-in

1. Go to **Authentication › Sign In / Providers › Email** and make sure the provider is **enabled**.
2. Go to **Authentication › Emails › Templates**. By default Supabase sends a *link*, but the app
   needs a *code*. Edit **both** of these templates:
   - **Magic link**, used when an existing host signs in
   - **Confirm sign up**, used the first time an email address is used

   Put the code in the body. For example:

   ```html
   <h2>Your Guest Experience sign-in code</h2>
   <p>Enter this code in the Guest Experience Host app:</p>
   <p style="font-size:28px;letter-spacing:6px"><strong>{{ .Token }}</strong></p>
   <p>It expires in one hour. If you didn't ask for it, ignore this email.</p>
   ```

3. **Email limits:** Supabase's built-in email sender only allows a few emails per hour, and it's
   meant for testing. That's fine for one host. Before you have other hosts or publish on Google Play,
   set up your own SMTP in **Authentication › Emails › SMTP settings**. Brevo, Resend and Amazon SES
   all have free tiers.

## 3. Put the URL and key into the build

Go to **Project Settings › API Keys** and copy:

- the **Project URL**, like `https://abcdefghijkl.supabase.co`
- the **publishable key** (`sb_publishable_…`). The older **anon** key (`eyJ…`) also works.

> **Never** use the **secret** key or the `service_role` key. Those bypass every rule and must never
> be put in an app.

Add both values to **`local.properties`** in the project root. This file is git-ignored.

```properties
supabase.url=https://abcdefghijkl.supabase.co
supabase.publishableKey=sb_publishable_xxxxxxxxxxxxxxxx
```

Then build both apps again.

For builds made by GitHub Actions (automatic updates and Play bundles), add the same two values under
**GitHub repo › Settings › Secrets and variables › Actions › Variables**. Use the **Variables** tab,
not Secrets:

| Variable | Value |
|---|---|
| `GE_SUPABASE_URL` | the Project URL |
| `GE_SUPABASE_PUBLISHABLE_KEY` | the publishable key |

If these are missing, CI still builds the apps, but without cloud. The TV then says "Cloud isn't set
up in this build".

## 4. Connect a TV

1. Install the new TV app and the new Host app.
2. **Host app:** sign in with your email and enter the code from the email.
3. **TV:** hold OK for 3 seconds (or choose ⚙), enter your PIN, then open **Cloud › Connect to cloud**.
   A 6-digit code appears. It changes every 15 minutes.
4. **Host app:** tap **Add TV**, give it a name, and enter the code. Within a few seconds the TV uploads
   what it's showing, and you can edit it from anywhere.

## Keeping a free project awake

Supabase pauses free projects after about a week without database activity. There are two safeguards:

- Every TV with cloud turned on checks in once a minute while its app or screensaver is showing.
- `.github/workflows/keep-supabase-awake.yml` calls a small `ping()` function twice a week. It needs the
  two repository variables above. You can also run it by hand from the **Actions** tab.

If the project does pause, TVs keep showing their last content. Restore the project from the
dashboard and everything continues.

## Limits on the free plan, for this app

| | |
|---|---|
| Database | 500 MB. One TV's content is about 2 KB. |
| Traffic | One check every minute is about 0.5 KB, so roughly 20 MB a month per TV. The free plan includes 5 GB. |
| Backups | None on the free plan. The cloud copy is small, and every TV keeps its own copy. |

## Security notes

- The TV's secret never leaves the TV unencrypted. It's stored with an Android Keystore key, and the
  database keeps only its SHA-256 hash.
- Claim codes are 6 digits, expire after 15 minutes, and only appear in PIN-protected Host Mode. Each
  host can make at most 10 wrong guesses an hour.
- The guest Wi-Fi password is stored in your account in the cloud. Only you and your TVs can read it.
  It's also shown to guests on the TV and in the QR code, so use a guest network's password.
- Photos chosen on the TV never leave the TV.

## Testing the SQL locally (optional)

The SQL file was tested on PostgreSQL 16 with an imitation of Supabase's `auth` schema. The tests
covered: register, claim, a wrong code, the rate limit, another host's access (denied), seed and push
from the TV, a stale push (conflict), a save with a stale version (conflict), the 64 KB size limit,
remove, account deletion, and that `anon` can't call host functions or read tables. To run the same
checks yourself, use the Supabase CLI: `supabase start`, then `supabase db reset`.
