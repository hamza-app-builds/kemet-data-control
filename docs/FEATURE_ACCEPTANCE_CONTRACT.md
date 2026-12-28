# Feature Acceptance Contract (Mandatory)

This contract applies to every user-visible feature and every defect fix in Mahbas ElData.

## Completion definition
1. The feature must be reachable and operable from the real app UI; no decorative or disconnected controls.
2. The UI must call the production engine/service and perform the intended operation on real inputs. A helper class, protocol primitive, sample screen, fake result, mock, static grep, or placeholder is not completion.
3. The complete path from user action through validation, VPN/socket/network execution, persistence, result, and UI feedback must be connected. Any standalone protocol implementation remains PARTIAL until used in the real user flow.
4. Handle permission denial/revocation, network changes, cancellation, timeout, retries, duplicate actions, process interruption, and recovery where applicable.
5. Add unit tests for invariants and integration/instrumented tests for observable end-to-end behavior.
6. VPN, Android permission, background service, Shizuku, socket/TCP, routing, battery, thermal, and data-usage behavior require physical-device evidence on named Android versions/devices. JVM tests and APK compilation do not prove this.
7. Every acceptance claim must link the exact commit, CI run/job, test output, APK hash, and device measurements.
8. UI labels must state the real capability. If force-stop needs Shizuku/system settings, never claim ordinary app privileges can kill another app's background process.

## Status
- OPEN: no working path or meaningful evidence.
- PARTIAL: code or isolated tests exist but the full UI-to-engine-to-observable-result path or required device proof is missing.
- CLOSED: all applicable criteria are demonstrated.
- A successful build, static check, unit test, screen, setting, or APK artifact alone never closes a feature.

## Network and data safety acceptance
- Measure actual Wi-Fi and cellular bytes independently on device; prove the configured policy cannot silently route bulk transfer over cellular.
- Test Wi-Fi/data on/off transitions and confirm the VPN/listener lifecycle matches the user-selected policy.
- Test TCP loss, retransmission, duplicate ACK, reordering, congestion backoff, MTU/fragmentation, IPv4/IPv6 policy, DNS, and app lifecycle through real socket flows.
- Test internet latency/throughput with concurrent local transfer; report measured impact rather than promising zero impact.
- Verify per-app rules in the real VPN packet path, including allow/deny/rate cap, background exceptions, restart, and rule persistence.

## Release evidence
Every release report lists the UI route, engine entry point, OS permission/service boundary, tests, exact CI run, APK signer fingerprint, APK SHA-256, device matrix, and remaining limitations. Preserve existing defect IDs.