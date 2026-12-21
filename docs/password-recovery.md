# Password login and Account recovery

## Save a recovery code

Save the code shown during setup in a secure offline location, separate from your
password and server. Anyone with this code can replace your password. Streamarr
shows it once. Existing Accounts can issue a code while signed in by entering
their current password. Issuing another immediately invalidates the previous one.
A linked Device session cannot issue or replace codes.

If you lose access, use the saved code and choose a new password. Save the new
code returned by recovery and discard the old one. Sign in with your email and
the new password on the same client within five minutes for a protected check.
If that window passes, ordinary sign-in and recovery remain available.

Before relying on this for the only ServerAdmin, issue and save a code. Existing
Accounts receive no code automatically on upgrade. Without a saved code, another
ServerAdmin may issue a separate password reset after fresh reauthentication.
A sole ServerAdmin with no saved code, usable password or session has no built-in
recovery path. The server never sends an email sign-in link.

## Public login

Use `POST /api/auth/login`. On HTTP 429, wait at least the number of seconds in
`Retry-After`. Keep recovery available and show the same choices for every email.
A refusal makes no journal entry and cannot prolong the wait. Failed checks leave
existing sessions and the Account's enabled state alone.

| Completed failures in 24 hours | Wait from the latest failure |
| --- | --- |
| 1–4 | None |
| 5 | 30 seconds |
| 6 | 1 minute |
| 7 | 2 minutes |
| 8 | 4 minutes |
| 9 | 8 minutes |
| 10 or more | 15 minutes |

All server instances share the Account's allowance. Pending checks hold capacity
before password verification. Once the initial allowance is spent, only one public
check can proceed after each wait. If only a pending check blocks login, the server
returns `Retry-After: 1`. A retry after one second can still be refused while the
check runs. An abandoned reservation expires in five minutes.
A successful login clears earlier failures. A verified password change starts a
new allowance, even if an old check finishes late. An automatic Argon2 parameter
upgrade keeps the same password revision.

## Deployment

Upgrade all instances together. Older servers do not understand password revisions.
Protect PostgreSQL and its backups, including the 30-day attempt journal and its
client addresses. Keep PostgreSQL time synchronized. Terminate TLS at a trusted
edge, overwrite forwarded headers there and limit requests per source across Accounts.
Include setup, login and both recovery paths in the edge policy. Keep request and
response bodies, cookies and authorization headers out of logs and traces.

Unknown addresses get the same schedule under a pseudonymous target derived using
a server-specific key and the normalized email. The journal records no email.
Each code has its own limit of five failures in 15 minutes followed by a 15-minute
wait. A wrong secret counts only against its resolved code. An unknown code
spends no other code's allowance. The security audit distinguishes saved code
issuance (`issueRecoveryCode`) and recovery (`recoverPassword`) from
ServerAdmin reset issuance (`issuePasswordReset`) and redemption
(`redeemPasswordReset`). A successful redemption records only the recovered
Account's identifier and the operation. A saved code contains a
256-bit random secret. Only its digest and lookup identifiers are stored.
Treat database restores carefully because restoring an old snapshot can restore
a previously replaced code.

The waits slow sustained guessing without permanently disabling a password.
A person who knows an email can still contend for public attempts. The policy
does not implement a permanent authenticator cutoff or establish NIST compliance.

## REST clients

Use JSON POST requests under `/api/auth` over TLS. See the [OpenAPI contract](openapi.json)
for request types. Send credentials only in request bodies or the server's designated
cookies. Keep them out of URLs, notifications, analytics, crash reports and logs.
Never cache these responses.

| Endpoint | Body fields | Successful response |
| --- | --- | --- |
| `/setup` | Existing setup fields | 201 with the session and a one-time display of `recoveryCode` |
| `/recovery-code` | `currentPassword` and an authenticated request | 200 with a new `recoveryCode` |
| `/recovery-code/redeem` | `code`, `newPassword`, optional `cookieMode` | 200 with a replacement `recoveryCode` and protection for the next login |
| `/password-reset/redeem` | ServerAdmin-issued `code`, `newPassword`, optional `cookieMode` | 200 with protection for the next login |

After either redemption, return to sign-in. The person must enter the Account's
email and new password. Successful redemption revokes refresh sessions. Previously
issued access tokens can last to their normal expiry. A disabled Account stays
disabled. An invalid code returns 404 `INVALID_CODE`, and a throttled check returns
429 `TOO_MANY_ATTEMPTS` with `Retry-After`.

If offline recovery returns 503 `RESOURCE_BUSY`, the Account was locked by another
change. Retry with the same code after that change finishes. This cancellation
does not use the code, add a failure or clear earlier failures. A journal outage
or uncertain commit can leave a reservation pending for up to five minutes.

- Browsers send `cookieMode: true` at redemption and login. Echo the CSRF cookie
  in `X-XSRF-TOKEN` on unsafe requests, including sign-in and recovery. The five-minute
  login proof travels in a Secure, HttpOnly, SameSite=Strict cookie scoped to
  `/api/auth/login`. The ServerAdmin reset response body is `{}` in this mode.
- Native clients disable cookies and omit `cookieMode` or set it to false. Hold
  the returned `loginProof` in memory and send it once as the optional field of
  that name in the normal login body, then discard it.

The proof reserves one check of that Account's new password even during another
public wait. A wrong password spends the proof and counts as a failure. The
proof expires after five minutes and is invalid after another password replacement.
