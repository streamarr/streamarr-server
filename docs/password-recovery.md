# Password login and Account recovery

## Save a recovery code

Save the code shown during setup in a secure offline location, separate from your
password and server. Anyone with this code can replace your password. Streamarr
shows it once. Existing Accounts can issue a code while signed in by entering
their current password. Issuing another immediately invalidates the previous one.
A linked Device session cannot issue or replace codes.

If you lose access, use the saved code and choose a new password. Save the new
code returned by recovery and discard the old one. Then sign in with your email
and the new password. Use the same client: the redemption made it a
[known client](#known-clients), so nobody else's guesses can delay it.

Before relying on this for the only ServerAdmin, issue and save a code. Existing
Accounts receive no code automatically on upgrade. Without a saved code, another
ServerAdmin may issue a separate password reset after fresh reauthentication.
A sole ServerAdmin with no saved code, usable password or session has no built-in
recovery path. The server never sends an email sign-in link.

## Login limits

Use `POST /api/auth/login`. The server counts each login under one of two limits:

- A known client has a limit of its own for each Account.
- All other clients share the Account's public limit.

Both limits follow this schedule:

| Completed failures in 24 hours | Wait from the latest failure |
| --- | --- |
| 1–4 | None |
| 5 | 30 seconds |
| 6 | 1 minute |
| 7 | 2 minutes |
| 8 | 4 minutes |
| 9 | 8 minutes |
| 10 or more | 15 minutes |

On HTTP 429, wait at least the number of seconds in `Retry-After`. The response
does not say which limit blocked the login. Keep recovery available and show the
same choices for every email. A refusal makes no journal entry and cannot prolong
the wait. Failed checks leave existing sessions and the Account's enabled state alone.

All server instances count under the same limits. Pending checks hold capacity
before password verification. After the fifth failure, the limit admits one check
after each wait. If only a pending check blocks login, the server returns
`Retry-After: 1`. A retry after one second can still be refused while the check
runs. An abandoned reservation expires in five minutes.

A successful login clears the failures of the limit that admitted it and leaves
the other limits alone. A new password starts every limit afresh, even if an old
check finishes late. An automatic Argon2 parameter upgrade changes no limit.

## Known clients

A client becomes a known client of an Account when a person proves on it that they
know the password or a code:

- They sign in, finish setup, accept an invitation or change the password.
- They redeem a code.

The server then gives the client a signed known-client token. The client sends the
token with each later login to that Account. Guesses from other clients cannot
delay it, and its own failures delay nobody else. A refresh, a reauthentication and
Device pairing give no token.

The token is not a credential. The person still enters the password at every login.

- The token lives for 365 days. Set `AUTH_KNOWN_CLIENT_TOKEN_TTL` to change that. The
  server refuses to start unless the token outlives the refresh token
  (`AUTH_REFRESH_TOKEN_TTL`).
- Every successful login gives the client a new token.
- A new password ends every earlier token of the Account. Only the client that set
  the password gets a new one.
- A token that has expired, or that belongs to another Account or an earlier password,
  changes nothing. The server applies the public limit and answers as it does for a
  login without a token.
- When a known client's own limit blocks it, the server answers 429. It does not try
  the public limit.

The server stores no token and keeps no list of known clients. The journal records
only the random ID of the client that attempted a login. The server therefore cannot
end the token of one client. To end them all, change the password.

## Deployment

Upgrade all instances together. Older servers do not understand password revisions
or known clients.

The key that signs access tokens also signs known-client tokens. A retired key in
`AUTH_TOKEN_VERIFICATION_KEYS` still verifies the tokens that it signed. When you
remove that key, those tokens end. Their clients then share the public limit until
the next successful sign-in.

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
| `/setup` | Existing setup fields | 201 with the session, a known-client token and a one-time display of `recoveryCode` |
| `/login` | `email`, `password`, optional `knownClientToken`, optional `cookieMode` | 200 with the session and a new known-client token |
| `/invitation/accept` | Existing invitation fields | 201 with the session and a known-client token |
| `/change-password` | `currentPassword`, `newPassword` and an authenticated request | 200 with the new session and a known-client token |
| `/recovery-code` | `currentPassword` and an authenticated request | 200 with a new `recoveryCode` |
| `/recovery-code/redeem` | `code`, `newPassword`, optional `cookieMode` | 200 with a replacement `recoveryCode` and a known-client token |
| `/password-reset/redeem` | ServerAdmin-issued `code`, `newPassword`, optional `cookieMode` | 200 with a known-client token |

After either redemption, return to sign-in. The person must enter the Account's
email and new password. Successful redemption revokes refresh sessions. Previously
issued access tokens can last to their normal expiry. A disabled Account stays
disabled. An invalid code returns 404 `INVALID_CODE`, and a throttled check returns
429 `TOO_MANY_ATTEMPTS` with `Retry-After`.

If offline recovery returns 503 `RESOURCE_BUSY`, the Account was locked by another
change. Retry with the same code after that change finishes. This cancellation
does not use the code, add a failure or clear earlier failures. A journal outage
or uncertain commit can leave a reservation pending for up to five minutes.

Browsers:

- Send `cookieMode: true`. The server then sets the known-client token as a cookie and
  leaves it out of the response body.
- The browser stores one cookie for each Account, `streamarr_known_client_<accountId>`.
  It is Secure, HttpOnly and SameSite=Strict, goes only to `/api/auth/login` and lives as
  long as the token. Signing out keeps it.
- Echo the CSRF cookie in `X-XSRF-TOKEN` on unsafe requests, including sign-in and
  recovery. The CSRF cookie lives as long as a known-client token. If the browser has
  lost it, load `/api/auth/status` first: the response sets a new one.
- After a login, the server deletes known-client cookies that no longer verify. For
  other Accounts, it keeps the newest eight.

Native clients:

- Disable cookies and omit `cookieMode` or set it to false.
- Store `knownClientToken` from every response that carries one, one for each Account.
  Replace the earlier token of that Account. Keep the token when the person signs out.
- Send it as `knownClientToken` in the body of the next login to that Account.
