# smart-trust-demo-impl

The [WHO SMART Trust Demonstrator IG](https://github.com/litlfred/smart-trust-demo) made executable
across two fictional countries, with a stand-in GDHCN trust-list host between them. All countries and
people are fictional test data.

| | Country | Server | Apps |
| --- | --- | --- | --- |
| Taifafeki | Medplum | Medplum | Taifafeki Facility Client (web): hospital EMR and clinic viewer |
| Onesa | HAPI behind the OHS gateway, Keycloak, the VHL service | HAPI | Onesa player app (Android): CHW, clinician and family roles |

```
Taifafeki · facility client                Onesa · Onesa app
┌─────────────────────────┐
│ J1  Dr Anan, hospital   │  newborn entry, print cards
│     EMR                 │
└───────────┬─────────────┘
            │ paper cards (DVC QR)
            ▼
            ┌─────────────────────────┐
            │ J2  Vilay, CHW phone    │  scan card, register household
            │     (offline)           │  (outbox uploads on signal)
            └───────────┬─────────────┘
                        │ sync + referral
                        ▼
            ┌─────────────────────────┐
            │ J3a Nurse Chanthason,   │  verify the cards
            │ J3b clinic tablet       │  match doses, schedule next
            │ Year                    │  a year of doses in Onesa
            └─────────────────────────┘
            ┌─────────────────────────┐
            │ J4.0 Bounmy, family     │  share records, consent
            │      wallet             │
            └───────────┬─────────────┘
                        │ VHL QR + passcode
┌───────────────────────▼─┐
│ J4.1 Dr Anan, clinic    │  scan link, passcode, view summary
│      viewer             │
└─────────────────────────┘
```

| Step | Who | App | Screens |
| --- | --- | --- | --- |
| J1 Vaccinated and recorded | Dr Anan | Facility Client, hospital EMR | newborn entry, S1, print cards |
| J2 Found and registered | Vilay (CHW) | Onesa app, phone, offline | scan card, S2, registration form, S3 |
| J3a A foreign record used for the next vaccine | Nurse Chanthason | Onesa app, tablet | referral inbox, S4 |
| J3b A foreign record used for the next vaccine | Nurse Chanthason | Onesa app, tablet | dose match picker, S5 |
| Year | Nurse Chanthason | Onesa app, tablet | record a dose |
| J4.0 Continuity across a border: one family, one phone | Bounmy | Onesa app, family phone | S6, share and consent, S7 |
| J4.1 Continuity across a border: a paediatrician in Taifafeki sees the full history | Dr Anan | Facility Client, clinic viewer | scan link and passcode, S8 |

## Repo layout

| Path | What |
| --- | --- |
| `apps/onesa/` | Onesa player app (Kotlin Multiplatform): `shared/`, `android/`, `desktop/` |
| `apps/taifafeki-client/` | Taifafeki Facility Client (React, with a small Node server) |
| `services/vhl/` | VHL service: share, passcode, withdraw, ITI-YY5 and ITI-68 |
| `services/issuer/` | Taifafeki card issuer (internal only): signs a card from a dose in Medplum with the mounted XXR card key, for the caller Medplum lets read it |
| `libs/hcert/`, `libs/trustkit/` | health-certificate verification; test keys, trust lists and card signer |
| `tools/control/` | `trust-demo`, the control CLI |
| `tools/qa/` | `make qa` checks |
| `stack/` | local stack for both countries (Docker Compose) |
| `ig/` | the IG's FHIR resources, generated at a pinned commit |
| `testkit/` | TEST ONLY keys, certificates and trust lists |
| `build-logic/`, `ig-codegen/` | Spotless conventions; Gradle plugin that generates player code from the IG |

## Run it locally

Requires JDK 21 (JDK 25 fails the Gradle build), Docker, Node 22 with pnpm, and an Android SDK for the app.
The `hcert-core` build also needs Gradle 8.x and `yarn` on the `PATH`, and `make ig-check` needs Python 3.12
or newer (macOS's own Python 3.9 fails).
`hcert-core` 0.1.0 comes from [smart-trust-tools](https://github.com/litlfred/smart-trust-tools) at `d94e21d`:

```
gradle -p <smart-trust-tools>/tools/hcert-kotlin publishToMavenLocal   # Gradle 8.x
```

The gateway builds the sibling clone `ohs-player-reference-backend-fork` on branch `trust-demo-household`,
so clone it next to this repository. Upstream lacks the household checker and the Subscription policy;
point `PLUGIN_SRC` at upstream only to compare behaviour.

```
make stack-up      # writes stack/.env and the TEST ONLY CA on first run, then builds and starts everything
trust-demo reset   # both countries to the story's starting state (below)
make stack-check   # every service answers, trust lists served
make stack-down
make stack-reset   # removes volumes and stack/.env; needed after a realm change
```

Hostnames are `<service>.<country>.<lan-ip>.sslip.io`, so phones on the same network reach the stack
without DNS setup. If the machine's LAN IP changes, rerun `make stack-up`.

| Service | Address |
| --- | --- |
| Onesa Keycloak | `http://keycloak.onesa.<lan-ip>.sslip.io:8480` |
| Onesa FHIR gateway | `http://gateway.onesa.<lan-ip>.sslip.io:8480` |
| Onesa VHL service | `https://vhl.onesa.<lan-ip>.sslip.io:8443` |
| Taifafeki Medplum | `http://medplum.kesaro.<lan-ip>.sslip.io:8480` (also on `https`, 8443) |
| Taifafeki Facility Client | `https://client.kesaro.<lan-ip>.sslip.io:8443` |
| Trust-list host | `http://trust.gdhcn.<lan-ip>.sslip.io:8480` |

HAPI listens on `127.0.0.1:18082` only. `make stack-up` creates a per-machine demo CA in `stack/tls/`
(TEST ONLY); trust `stack/tls/ca.crt` once in the demo browser or tablet, since camera scanning needs
a secure context. Logins `vilay`, `chanthason`, `bounmy`, `khamla` and `trustdemo-admin` share the password in
`stack/.env` (`TRUSTDEMO_USER_PASSWORD`). Medplum's super-admin settings apply only when its database
is first created, so a stack made before them needs `make stack-reset` once.

### Build the app

Settings come from environment variables, which win over `local.properties`; see
`local.properties.sample` for the keys. Point them at your stack, then build:

```
export OAUTH_ISSUER=http://keycloak.onesa.<lan-ip>.sslip.io:8480/realms/onesa
export FHIR_BASE_URL=http://gateway.onesa.<lan-ip>.sslip.io:8480/fhir/
export VHL_BASE_URL=https://vhl.onesa.<lan-ip>.sslip.io:8443
export TRUST_LIST_URL=http://trust.gdhcn.<lan-ip>.sslip.io:8480/local-test-list.json
JAVA_HOME=/usr/lib/jvm/java-21-openjdk-amd64 ./gradlew :apps:onesa:android:assembleDebug
```

The debug build trusts `stack/tls/ca.crt`, so `make stack-up` comes first. Sign in with the story's users.

### Test

| Command | Covers |
| --- | --- |
| `./gradlew check` (or `make test`) | Kotlin unit and integration tests, Spotless |
| `pnpm test` in `apps/taifafeki-client/`, after `make hcert-js` | the facility client (`pnpm typecheck` too) |
| `make stack-check` | the running stack, after `trust-demo reset` |
| `make qa` | repo scans, static checks, screens agreement |
| `make ig-check` | `ig/resources/` matches the pinned IG |

## Control CLI

`trust-demo` drives the story from outside the apps (`./gradlew :tools:control:installDist`, then
`tools/control/build/install/control/bin/trust-demo`).

| Command | Does |
| --- | --- |
| `reset` | both countries to the starting state, Somsak registered with his Hep B and BCG doses and a signed card for each (J1 done); registers the webhook. `--before-j1` leaves him not yet entered, to run J1 live |
| `status` | the current step, worked out from the records (`--current` prints only it) |
| `journeys` | each app's box with its journeys, live from the records; also heads `status` |
| `inspect [J1\|J2\|J3a\|J3b\|Year\|J4.0\|J4.1]` | the records behind the current or named step (`--json` in full) |
| `watch` | follows the story live from HAPI's webhook and a poll |
| `family add --patient <id> --username <name>` | a family-wallet login for a registered parent, with a one-time password (needs `FHIR_GATEWAY_KEYCLOAK_CLIENT_SECRET` in the env file) |
| `groups add <count>` / `groups list` | add numbered, walled-off copies of the cast (records on both servers, four Keycloak logins and Anan's Medplum login each; a group a failed add left half made is completed first), or list the groups with their usernames and story step; every login uses `TRUSTDEMO_USER_PASSWORD` |
| `qr <card>` | prints a test QR (`--text` for pasting) |
| `time move J4.0` | shifts every story date so J4.0 falls today (`--dry-run`, `--with-year-doses`) |
| `time move-ready` | moves the default demo and each codelab group whose story waits at the Year step (J3b synced, nothing shared) to J4.0 with the year's doses; on a server, `infra/gcp/server.sh auto-year on` runs it every minute at low priority, and `off` stops it |
| `time expire-consents` | ends the current consents a minute ago |

`status`, `journeys`, `inspect` and `watch` follow Somsak unless given `--newborn <hospital number>`. A
newborn is found on Medplum by that number and on Onesa through the fingerprints of the cards issued for it.
`--group N` points `status`, `journeys`, `inspect`, `watch`, `qr`, `time` and `reset` at codelab group N (its
Somsak, its facility on Onesa, its hospital and clinic on Medplum) and leaves the default demo and other groups
alone; `family add --group N` tags the login with the group, so `reset --group N` deletes it, and refuses a parent
the group's facility does not manage.

`family add` refuses a Patient that is not on Onesa, a username or parent that already has a login, and a parent
with no household: the wallet reaches a household from the parent's Patient link to a RelatedPerson, as the Group
that RelatedPerson manages (the informant of Register Household) or the Group its child belongs to. Both parents
view the household; only the informant shares it. The login carries `fhirUser=Patient/<id>` and the family group,
as `bounmy` does, and signs in with the shared `TRUSTDEMO_USER_PASSWORD`.

Run on its own in a terminal, `trust-demo` opens an arrow-key menu (map, current step, QR, inspect,
watch, move time, reset). Piped, or without colour or Unicode, the map falls back to ASCII.

## Walk the story

Start with `make stack-up && trust-demo reset` (or on a server, [docs/deploy.md](docs/deploy.md)), and keep `trust-demo watch` open in a second terminal.

| Step | Do | Test QR | CLI shows |
| --- | --- | --- | --- |
| J1 | Done by `reset`, cards included: Print lists both as issued. To run it live, `reset --before-j1`, then Dr Anan, Facility Client: enter Somsak's discharge (birth and doses dated 70 days before the reset day: the reset day is the IG's J3, when Somsak is 10 weeks old), open Print: the issuer signs each dose's card on first print | | `status` moves to J2 once the doses exist; `qr somsak-hepb` and `somsak-bcg` work straight after `reset`, and after `reset --before-j1` once the cards are printed (before that: "print the cards in J1 first") |
| J2 | Vilay, Onesa app, phone offline: scan a card, register the household, refer Somsak | `trust-demo qr somsak-hepb`, `somsak-bcg` | `inspect J2`: household, Somsak, referral |
| J3a | Chanthason, tablet: open the referral, scan the cards, verify | the same two cards | `inspect J3a`: verification Provenances |
| J3b | Chanthason: match the doses to the Onesa schedule (the 6-week doses are overdue at 10 weeks), book the next visit | | `inspect J3b`: ConceptMap entry, schedule |
| Year | Chanthason: record doses, or `trust-demo time move J4.0 --with-year-doses` | | `inspect Year` |
| J4.0 | Bounmy, family wallet: share Somsak's records, set a passcode, consent | | `inspect J4.0`: shares, links |
| J4.1 | Dr Anan, Facility Client viewer: paste the link, enter the passcode, view the summary | the link from the wallet | `inspect J4.1`: access AuditEvents |

`trust-demo time move J4.0` goes between J3 and J4.0 (it refuses while shares exist); try it with `--dry-run` first.

J2 works offline: registrations wait in an outbox on the phone and upload when signal returns.
`trust-demo qr who-hepb` and `who-bcg` print WHO's published XXR example cards.

Refusal paths, all at J4.1:

| Case | How |
| --- | --- |
| Wrong passcode, attempts left | enter a wrong passcode; the viewer shows the attempts remaining |
| Locked | three wrong passcodes lock the share for good; Bounmy re-shares to recover |
| Withdrawn | Bounmy withdraws the link in the wallet, then Dr Anan opens it |
| Expired | `trust-demo time expire-consents`, then open the link |
| Unknown key | paste the output of `trust-demo qr unknown-key-link --text` |

### With a new household

1. J1: Dr Anan registers a new newborn with a new hospital number and prints the cards.
2. J2: Vilay scans a card and runs Register Household with the wallet parent as the informant.
3. Before J4.0: `trust-demo family add --patient <parent's Patient id> --username <name>`; sign in to the wallet with the one-time password.
4. Follow it with `trust-demo status --newborn <hospital number>` (the same flag on `journeys`, `inspect`, `watch`). `time move J4.0` and `qr somsak-*` stay Somsak's.

## Departures from the IG

- The VHL service is HTTPS only (hcert-core and the IHE VHL rule require it).
- Verification and adjudication Provenances also target the Patient, so staff apps can write and sync them through the gateway.
- The receipt Provenance names the holder ("VHL for <name>"), as the IG's `TrustDemoJ41Received` example does.
- The app is named "Taifafeki Facility Client" where the IG's device frame says "OHS Facility Client 2.4.1".
- SDC's form layout is kept as it is.
- A verified dose's CVX comes from a product table, since the IG has no rule.
- The gateway image carries a patch to the core (`stack/onesa/fhir-gateway-balp-query-per-search.patch`) so that each search is audited once (IHE BALP Query), and a failed audit write is logged without failing the request.
- Hep B's `vaccineCode.text` is the schedule display.
- Registration works offline through an outbox; a registration the gateway refuses keeps its local records, marked refused with the reason on the Sync tab.
- Fractional seconds are trimmed from downloaded records, because fhir-engine `2.0.0-alpha04` cannot index them.
- A Consent's `sourceAttachment` is dropped from the phone's copy, because fhir-engine `2.0.0-alpha04` indexes it as a reference and fails; the phone never uploads Consents.
- The clinic's server sees the link's key once, while verifying the link's signature; it never stores it or returns it; the browser decrypts with its own copy.

## Security boundaries

- Everything in `testkit/` is TEST ONLY and public on purpose.
- The demo CA in `stack/tls/` is per machine and local only; never trust it elsewhere.
- Never commit `stack/.env`, `stack/tls/` or `stack/taifafeki/secrets/`.
- HAPI has no authentication and stays internal: loopback only, reached through the gateway.

## Live

The same CLI, apps and check run against a server brought up from `infra/` (`BASE_DOMAIN=demo.example.org`: `<svc>.<country>.demo.example.org`, HTTPS on 443 with public certificates, HAPI on loopback).

| Address | What | Sign in |
| --- | --- | --- |
| `https://web.onesa.<base_domain>` | Onesa web portal (OHS Player Web) | Onesa logins (`vilay`, `chanthason`, a group's `vilayN`, ...) |
| `https://client.kesaro.<base_domain>` | Taifafeki facility client | `anan@kesaro.example`, a group's `ananN@kesaro.example` |
| `https://dashboard.onesa.<base_domain>/superset/dashboard/onesa-access/` | access and journey dashboard (Superset) | `viewer`, read-only, with `TRUSTDEMO_USER_PASSWORD`; `admin` with `SUPERSET_ADMIN_PASSWORD` |

The dashboard needs `server.sh up --pipes`, `SUPERSET_HOST` and `server.sh nginx`; `server.sh dashboard` then builds it. The pipeline syncs every 15 minutes, and every `trust-demo reset` rebuilds the dashboard's tables from a full run, so deleted records drop out.

- CLI, on the server: `trust-demo reset --stack-env infra/.env` (and `status`, `watch`, `time move J4.0`, ...; the option goes after the subcommand). An env file with `STACK_HOST` is local; one with `BASE_DOMAIN` is live. `reset` writes the facility client's secrets to `stack/taifafeki/secrets/`, which `infra/docker-compose.taifafeki.yaml` mounts.
- Onesa APK: build with the live URLs, e.g. `OAUTH_ISSUER=https://keycloak.onesa.demo.example.org/realms/onesa FHIR_BASE_URL=https://gateway.onesa.demo.example.org/fhir/ VHL_BASE_URL=https://vhl.onesa.demo.example.org TRUST_LIST_URL=https://trust.gdhcn.demo.example.org/local-test-list.json ./gradlew :apps:onesa:android:assembleRelease`. Release trusts the system CAs and allows no cleartext; a debug build gets the demo CA only for a VHL host under the stack's wildcard-DNS names.
- The facility client needs no demo CA (`NODE_EXTRA_CA_CERTS` is optional) and takes every host from its environment.
- Bring-up from nothing: [docs/deploy.md](docs/deploy.md).
- Check: `stack/check.sh infra/.env` tests the live URLs over HTTPS without the demo CA, after `trust-demo reset --stack-env infra/.env`.

## Deploying

`infra/` is the server stack, derived from [`ohs-player-reference-infrastructure`](https://github.com/ohs-foundation/ohs-player-reference-infrastructure/tree/5c87af6) at `5c87af6`, with `infra/gcp/` provisioning a Google Cloud VM. The end-to-end runbook, from `tofu apply` to the phones, is [docs/deploy.md](docs/deploy.md); the pieces are in [infra/README.md](infra/README.md) and [infra/gcp/README.md](infra/gcp/README.md).

`infra/gcp/server.sh` runs the server steps from the laptop; `infra/gcp/server.sh status` verifies a live server (container health, every public endpoint, certificate expiry). The runbook's [Troubleshooting](docs/deploy.md#troubleshooting) covers the snags met deploying it.

## Links

| | |
| --- | --- |
| [WHO SMART Trust Demonstrator IG](https://litlfred.github.io/smart-trust-demo/) | the IG this builds: [business processes](https://litlfred.github.io/smart-trust-demo/business-processes.html), [personas](https://litlfred.github.io/smart-trust-demo/personas.html), [scenarios](https://litlfred.github.io/smart-trust-demo/scenarios.html), [functional requirements](https://litlfred.github.io/smart-trust-demo/functional-requirements.html) |
| [IG source](https://github.com/litlfred/smart-trust-demo/tree/c355acba3153379f6fc3eb75a04d544427f64b01) | the pinned commit `c355acb` behind `ig/resources/` |
| [WHO SMART Trust](https://smart.who.int/trust) | the trust framework |
| [GDHCN](https://www.who.int/initiatives/global-digital-health-certification-network) | the Global Digital Health Certification Network |
| [smart-trust-tools](https://litlfred.github.io/smart-trust-tools/) ([source at `d94e21d`](https://github.com/litlfred/smart-trust-tools/tree/d94e21d)) | `hcert-core` and the trust tooling |
| [IHE VHL profile](https://profiles.ihe.net/ITI/VHL/) | Verifiable Health Links, which `services/vhl/` implements |
| [HCERT spec](https://github.com/ehn-dcc-development/hcert-spec) | the health certificate format of the cards |
| [OHS player reference](https://github.com/ohs-foundation/ohs-player-reference-backend), [FHIR gateway](https://github.com/ohs-foundation/fhir-gateway), [infrastructure](https://github.com/ohs-foundation/ohs-player-reference-infrastructure) | the Open Health Stack parts this extends |
| [Medplum](https://www.medplum.com/) | Taifafeki's server |
| [OpenTofu](https://opentofu.org/docs/) | provisions `infra/gcp` |
| [Artifact Registry](https://cloud.google.com/artifact-registry/docs/docker/authentication), [IAP TCP forwarding](https://cloud.google.com/iap/docs/using-tcp-forwarding) | the image registry and the SSH path |

Licensed under Apache-2.0. Third-party licenses: [docs/licenses.md](docs/licenses.md).
