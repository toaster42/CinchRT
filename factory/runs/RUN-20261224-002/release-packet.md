# SPEC-012 release packet

## 1. Decision

The user [approved Gate 2](gate2-approved.json) following a successful LAN smoke test. Local branch `spec-012/openai-compatible-inference` contains the work for RUN-20261224-002. Remote delivery remains pending verification.

## 2. Scope

Android and Desktop Chat support an explicit API destination, protected credentials, streaming and cancellation. Local remains the default. Agent execution and benchmarks stay local.

## 3. Verification

See the [commands, AC matrix and APK digest](verification.md). All 402 non-Android tests passed. Android lint and assembly succeeded. The Android run passed 279 of 282 tests. The final build includes changes for the three failures without a subsequent Android test run. No verification-passed receipt was issued.

After that report, a Bonsai 27B Chat Completions request streamed through the private LAN endpoint to completion. The user reported success testing the endpoint. This is a manual smoke check for AC-11. The model was unloaded and both listeners were closed.

## 4. Adversarial Review & Remediation Summary

**Patch Risk & Blast Radius** — Medium. Changes affect shared Chat, platform credential stores and outbound inference. Plain HTTP exposes messages and credentials on the network path. Keep it opt-in. The Android platform cleartext policy remains unchanged. Local agent UI and editor handoff fixes remain unverified. No independent review was recorded.

## 5. Run metrics

Five waves and seven tasks. No cost telemetry available.

## 6. Linear Walkthrough & Key Trade-Offs

1. ModelsScreen and ApiSettingsDialog collect a connection. AndroidConnectionStore and DesktopConnectionStore manage platform storage.
2. ChatViewModel and ChatSessionController select the destination and separate histories.
3. HttpChatClient sends requests and CompletionStream decodes deltas. AndroidLanTransport isolates private LAN HTTP using CIO.
4. ChatScreen and ChatToolbarAndComposer display controls and streamed output.

**Rejected Alternatives** — Automatic fallback could send local content to a remote server unexpectedly. Global cleartext access would affect unrelated clients.

## 7. Spec Delta & Public Docs Reconciliation

The Android CIO dependency was integrated before physical testing. User feedback followed assembly. README and developer setup document both connection types. The [approved spec](../../specs/SPEC-012-openai-compatible-inference.md) remains unchanged for hash verification.

## 8. Rollback

Switch to Local and forget the connection to erase its credentials. Revert the feature commit to withdraw the implementation.
