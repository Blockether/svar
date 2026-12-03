# Changelog

All notable changes to this project will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

## [v0.7.254] - 2026-12-03

### Changed
- fix(llm): keep the prompt-cache identity when an OAuth token renews
- docs(agents): write guidance as decision rules
- release: update version files for v0.7.253, bump to next dev version


## [v0.7.253] - 2026-12-01

### Changed
- perf(modelsdev): read the catalog per provider from compiled shards
- perf(routing): select providers in one pass
- release: update version files for v0.7.252, bump to next dev version


## [v0.7.252] - 2026-11-27

### Changed
- fix(router): serve an explicit GPT-6.1 Sol choice on Codex
- release: update version files for v0.7.251, bump to next dev version


## [v0.7.251] - 2026-11-27

### Changed
- feat(llm): log response header time and request ID in stream profile
- release: update version files for v0.7.250, bump to next dev version


## [v0.7.250] - 2026-11-26

### Changed
- feat(router): add Codex ultrafast service mode
- release: update version files for v0.7.249, bump to next dev version


### Changed
- Add the `ultrafast` service tier for OpenAI Codex. Use `provider-fast-modes`
  to list the modes and pass a map of provider IDs to mode names to `fast-mode-router`.
- The stream progress profile now records `:headers-ms`, the time until the
  response headers arrived, and `:request-id`, the upstream request ID. Use them
  to tell an upstream that holds a request from an open stream that sends nothing.

## [v0.7.249] - 2026-11-25

### Changed
- fix(failure): report Codex and Claude plan limits with their reset
- release: update version files for v0.7.248, bump to next dev version


## [v0.7.248] - 2026-11-25

### Changed
- feat(llm): add Google Antigravity on Cloud Code
- release: update version files for v0.7.247, bump to next dev version


## [v0.7.247] - 2026-11-25

### Changed
- feat(llm): add Google Antigravity on Cloud Code
- release: update version files for v0.7.246, bump to next dev version


## [v0.7.246] - 2026-11-23

### Changed
- feat(router): add z.ai GLM-5.4 on the Coding Plan
- release: update version files for v0.7.245, bump to next dev version


## [v0.7.245] - 2026-11-22

### Changed
- fix(llm): send GPT-6.2 system prompts as leading developer input
- release: update version files for v0.7.244, bump to next dev version


## [v0.7.244] - 2026-11-22

### Changed
- fix(llm): report a host stop as a cancel, not a provider failure
- fix(failure): keep a 5xx that names authentication transient
- release: update version files for v0.7.243, bump to next dev version


## [v0.7.243] - 2026-11-22

### Changed
- fix(llm): retry a TLS handshake that ends with a version alert
- release: update version files for v0.7.242, bump to next dev version


## [v0.7.242] - 2026-11-21

### Changed
- fix(llm): report a size close that arrives during the upload
- release: update version files for v0.7.241, bump to next dev version


## [v0.7.241] - 2026-11-17

### Changed
- feat(router): add GPT-6.2 Sol and Astra, retire old Codex GPTs
- release: update version files for v0.7.240, bump to next dev version


## [v0.7.240] - 2026-11-14

### Changed
- fix(llm): price fallback replies and preserve refusal outcomes
- release: update version files for v0.7.239, bump to next dev version


## [v0.7.239] - 2026-11-14

### Changed
- fix(llm): drop the declined model's tool call on a streamed fallback
- feat(llm): support Anthropic server-side refusal fallback
- release: update version files for v0.7.238, bump to next dev version


## [v0.7.238] - 2026-11-13

### Changed
- test(retry): age the stale health stamp on the monotonic clock (vis#476)
- release: update version files for v0.7.237, bump to next dev version


## [v0.7.237] - 2026-11-13

### Changed
- fix(retry): measure retry budgets on a monotonic clock (vis#476)
- release: update version files for v0.7.236, bump to next dev version


## [v0.7.236] - 2026-11-13

### Changed
- fix(router): give unlisted line models their line limits
- release: update version files for v0.7.235, bump to next dev version


## [v0.7.235] - 2026-11-12

### Changed
- feat(router): list newer previews, hide superseded models
- release: update version files for v0.7.234, bump to next dev version


## [v0.7.234] - 2026-11-11

### Changed
- feat(router): add Claude Fable 5.2 to GitHub Copilot
- release: update version files for v0.7.233, bump to next dev version


## [v0.7.233] - 2026-11-11

### Changed
- fix(llm): re-send output budget after answer text (vis#464)
- release: update version files for v0.7.232, bump to next dev version


## [v0.7.232] - 2026-11-11

### Changed
- fix(llm): send no key header when a provider has no API key
- release: update version files for v0.7.231, bump to next dev version


## [v0.7.231] - 2026-11-10

### Changed
- fix(router): leave ASR, audio and realtime models out of model lists
- release: update version files for v0.7.230, bump to next dev version


## [v0.7.230] - 2026-11-10

### Changed
- feat(router): leave media and embedding models out of model lists
- release: update version files for v0.7.229, bump to next dev version


## [v0.7.229] - 2026-11-10

### Changed
- fix(modelsdev): drop token limits that are not positive
- release: update version files for v0.7.228, bump to next dev version


## [v0.7.228] - 2026-11-10

### Changed
- feat(router): add Claude Fable 5.2
- release: update version files for v0.7.227, bump to next dev version


## [v0.7.227] - 2026-11-09

### Changed
- fix(llm): keep tool call id and name across blank fragments
- release: update version files for v0.7.226, bump to next dev version


## [v0.7.226] - 2026-11-09

### Changed
- fix(usage): read the thinking tokens that Anthropic reports
- release: update version files for v0.7.225, bump to next dev version


## [v0.7.225] - 2026-11-09

### Changed
- fix(usage): estimate hidden Claude thinking as reasoning tokens
- release: update version files for v0.7.224, bump to next dev version


## [v0.7.224] - 2026-11-06

### Changed
- fix(failure): retry a TLS handshake that the peer ends (#447)
- test: drop constant pins, duplicate cases and tautologies
- release: update version files for v0.7.223, bump to next dev version


## [v0.7.223] - 2026-11-03

### Changed
- feat(router): stop offering glm-5.2 on Z.AI
- release: update version files for v0.7.222, bump to next dev version


## [v0.7.222] - 2026-11-03

### Changed
- feat(models): refresh the models.dev snapshot (#433 Copilot Sonnet 5.5)
- fix(router): keep the long-input cache-write tier beside a 5m rate
- release: update version files for v0.7.221, bump to next dev version


## [v0.7.221] - 2026-11-02

### Changed
- fix(threads): unbox the refused-prefix start offset
- feat(sessions): enable Anthropic auto-open by default
- feat(sessions): support Anthropic Message Threads
- release: update version files for v0.7.220, bump to next dev version


## [v0.7.220] - 2026-11-02

### Changed
- fix(router): re-send a mid-stream 529 that streamed only reasoning
- revert(llm): drop per-message identity caches
- release: update version files for v0.7.219, bump to next dev version


## [v0.7.219] - 2026-11-01

### Changed
- perf(llm): reuse per-message replay and wire work across requests
- release: update version files for v0.7.218, bump to next dev version


## [v0.7.218] - 2026-11-01

### Changed
- perf(modelsdev): normalize each provider's catalog models once
- release: update version files for v0.7.217, bump to next dev version


## [v0.7.217] - 2026-11-01

### Changed
- perf(llm): let preflight reuse a host message token counter
- release: update version files for v0.7.216, bump to next dev version


## [v0.7.216] - 2026-10-31

### Changed
- perf(llm): stop the stream watchdog clock while no stream runs
- build(deps): bump babashka http-client to 0.4.26
- release: update version files for v0.7.215, bump to next dev version


## [v0.7.215] - 2026-10-27

### Changed
- fix(llm): report text-free progress and log WebSocket restarts
- release: update version files for v0.7.214, bump to next dev version


## [v0.7.214] - 2026-10-23

### Changed
- fix(llm): resend once on a stale pooled connection
- release: update version files for v0.7.213, bump to next dev version


## [v0.7.213] - 2026-10-23

### Changed
- fix(failure): name content-filter stops (Blockether/vis#413)
- release: update version files for v0.7.212, bump to next dev version


## [v0.7.212] - 2026-10-22

### Changed
- fix(router): accept string ids in prompt-cache and fast-mode policies
- release: update version files for v0.7.211, bump to next dev version


## [v0.7.211] - 2026-10-22

### Changed
- feat(llm): own prompt-cache placement, fast mode and watchdogs
- release: update version files for v0.7.210, bump to next dev version


## [v0.7.210] - 2026-10-22

### Changed
- fix(llm): let the router own retries of routed calls
- release: update version files for v0.7.209, bump to next dev version


## [v0.7.209] - 2026-10-22

### Changed
- feat(router): add fail-fast rate-limit policy
- test: run live tests on gpt-oss-120b
- fix(spec): unwrap a scalar that a model wraps in a map or vector
- fix(jsonish): read streaming prefixes that end inside a value
- fix(llm): name the bad field in the format-retry prompt
- fix(spec): reject wrong field shapes in parsed replies
- test: run live tests on fast Blockether One models
- test(llm): stop real backoff sleeps in two unit tests
- release: update version files for v0.7.208, bump to next dev version


## [v0.7.208] - 2026-10-21

### Changed
- fix(llm): send Codex text verbosity and auto reasoning summary
- release: update version files for v0.7.207, bump to next dev version


## [v0.7.207] - 2026-10-21

### Changed
- perf(llm): keep only the first system message in instructions
- release: update version files for v0.7.206, bump to next dev version


## [v0.7.206] - 2026-10-20

### Changed
- fix(llm): treat a blank reply with billed output as a cap (#2)
- release: update version files for v0.7.205, bump to next dev version


## [v0.7.205] - 2026-10-20

### Changed
- fix(llm): log per-call stream and response signals at debug
- release: update version files for v0.7.204, bump to next dev version


## [v0.7.204] - 2026-10-19

### Changed
- fix(router): name the route on a fallback provider's failure
- release: update version files for v0.7.203, bump to next dev version


## [v0.7.203] - 2026-10-08

### Changed
- feat(router): support Claude Haiku 5.5
- release: update version files for v0.7.202, bump to next dev version


## [v0.7.202] - 2026-10-06

### Changed
- feat(router): offer every provider-native reasoning rung
- release: update version files for v0.7.201, bump to next dev version


## [v0.7.201] - 2026-10-06

### Changed
- fix(llm): count thinking-block pings as model progress
- release: update version files for v0.7.200, bump to next dev version


## [v0.7.200] - 2026-10-06

### Changed
- feat(router): let callers choose Claude thinking display
- release: update version files for v0.7.199, bump to next dev version


## [v0.7.199] - 2026-10-06

### Changed
- feat(llm): add prompt-cache warm request
- release: update version files for v0.7.198, bump to next dev version


## [v0.7.198] - 2026-10-05

### Changed
- perf(router): omit Claude adaptive thinking display
- release: update version files for v0.7.197, bump to next dev version


## [v0.7.197] - 2026-10-02

### Changed
- fix(copilot): require discovered model limits for Vis #304
- release: update version files for v0.7.196, bump to next dev version


## [v0.7.196] - 2026-10-01

### Changed
- feat(usage): add output tokens-per-second for model calls
- release: update version files for v0.7.195, bump to next dev version


## [v0.7.195] - 2026-09-30

### Changed
- fix(router): honor :reasoning :off on every wire
- release: update version files for v0.7.194, bump to next dev version


## [v0.7.194] - 2026-09-29

### Changed
- feat(router): add GPT-6.1 Sol model support
- release: update version files for v0.7.193, bump to next dev version


## [v0.7.193] - 2026-09-29

### Changed
- feat(router): own auth credential recovery
- release: update version files for v0.7.192, bump to next dev version


## [v0.7.192] - 2026-09-29

### Changed
- feat(router): own same-provider stream recovery
- release: update version files for v0.7.191, bump to next dev version


## [v0.7.191] - 2026-09-29

### Changed
- fix(llm): own output-budget recovery for vis#296
- release: update version files for v0.7.190, bump to next dev version


## [v0.7.190] - 2026-09-29

### Changed
- fix(stream): preserve output-cap evidence for vis#296
- release: update version files for v0.7.189, bump to next dev version


## [v0.7.189] - 2026-09-29

### Changed
- feat(router): expose model output ceiling for max-tokens retries
- release: update version files for v0.7.188, bump to next dev version


## [v0.7.188] - 2026-09-29

### Changed
- fix(router): sort models by vendor, newest version first
- release: update version files for v0.7.187, bump to next dev version


## [v0.7.187] - 2026-09-28

### Changed
- feat(router): support Claude Opus and Sonnet 5.5
- release: update version files for v0.7.186, bump to next dev version


## [v0.7.186] - 2026-09-28

### Changed
- refactor(router): convert extra-body keys once (Blockether/vis#291)
- release: update version files for v0.7.185, bump to next dev version


## [v0.7.185] - 2026-09-28

### Changed
- feat(core): expose canonical-extra-body (Blockether/vis#291)
- release: update version files for v0.7.184, bump to next dev version


## [v0.7.184] - 2026-09-28

### Changed
- fix(router): dedupe JSON-keyed extra-body members (Blockether/vis#291)
- release: update version files for v0.7.183, bump to next dev version


## [v0.7.183] - 2026-09-28

### Changed
- fix(anthropic): strip JSON-keyed OpenAI options
- release: update version files for v0.7.182, bump to next dev version


## [v0.7.182] - 2026-09-26

### Changed
- feat(router): hide outdated model versions from lists
- release: update version files for v0.7.181, bump to next dev version


## [v0.7.181] - 2026-09-26

### Changed
- feat(router): hide stealth, preview and old MiMo models from lists
- release: update version files for v0.7.180, bump to next dev version


## [v0.7.180] - 2026-09-26

### Changed
- feat(router): sort models in one canonical cross-provider order
- release: update version files for v0.7.179, bump to next dev version


## [v0.7.179] - 2026-09-25

### Changed
- feat(core): expose provider catalog, token and pricing API
- release: update version files for v0.7.178, bump to next dev version


## [v0.7.178] - 2026-09-25

### Changed
- fix(llm): update Claude Code OAuth user agent
- release: update version files for v0.7.177, bump to next dev version


## [v0.7.177] - 2026-09-22

### Changed
- fix(context): unify provider metadata and input budgets
- release: update version files for v0.7.176, bump to next dev version


## [v0.7.176] - 2026-09-22

### Changed
- feat(router): add GPT-6 Sol and Luna model support
- release: update version files for v0.7.175, bump to next dev version


## [v0.7.175] - 2026-09-22

### Changed
- fix(router): align Astra limits and pricing with the catalog
- release: update version files for v0.7.174, bump to next dev version


## [v0.7.174] - 2026-09-22

### Changed
- feat(router): add Claude Opus 5.5 to Anthropic and the coding plan
- release: update version files for v0.7.173, bump to next dev version


## [v0.7.173] - 2026-09-21

### Changed
- feat(router): curate GLM-5.3-FlashX on every z.ai surface
- release: update version files for v0.7.172, bump to next dev version


## [v0.7.172] - 2026-09-17

### Changed
- refactor(copilot): one github-copilot provider, no plan-tier ids
- release: update version files for v0.7.171, bump to next dev version


## [v0.7.171] - 2026-09-15

### Changed
- fix(tokens): count quoted special tokens instead of throwing
- release: update version files for v0.7.170, bump to next dev version


## [v0.7.170] - 2026-09-14

### Changed
- perf(cache): render canonical sort keys once
- release: update version files for v0.7.169, bump to next dev version


## [v0.7.169] - 2026-09-13

### Changed
- fix(copilot): normalize endpoints and Luna input limits
- release: update version files for v0.7.168, bump to next dev version


## [v0.7.168] - 2026-09-12

### Changed
- fix(router): preserve retry after watchdog timeout #210
- release: update version files for v0.7.167, bump to next dev version


## [v0.7.167] - 2026-09-11

### Changed
- fix(tokens): expose request accounting (Blockether/vis#186)
- release: update version files for v0.7.166, bump to next dev version


## [v0.7.166] - 2026-09-10

### Changed
- fix(tokens): count prepared Responses requests in preflight
- release: update version files for v0.7.165, bump to next dev version


## [v0.7.165] - 2026-09-09

### Changed
- fix(responses): keep large replays on WebSocket by default
- test(tokens): cover dense nested tool results
- release: update version files for v0.7.164, bump to next dev version


## [v0.7.164] - 2026-09-08

### Changed
- fix(responses): consume streamed output items once
- release: update version files for v0.7.163, bump to next dev version


## [v0.7.163] - 2026-09-08

### Changed
- perf(router): load tokenizer encodings on first use
- release: update version files for v0.7.162, bump to next dev version


## [v0.7.162] - 2026-09-08

### Changed
- test(llm): cover empty WebSocket polling slices
- perf(llm): answer an empty WebSocket slice with nil, not a throw
- release: update version files for v0.7.161, bump to next dev version


## [v0.7.161] - 2026-09-07

### Changed
- fix(tokens): estimate hidden reasoning without counting signatures
- release: update version files for v0.7.160, bump to next dev version


## [v0.7.160] - 2026-09-07

### Changed
- fix(llm): replay a prewarmed inference whose continuation never starts
- release: update version files for v0.7.159, bump to next dev version


## [v0.7.159] - 2026-09-06

### Changed
- fix(llm): type host interrupts and bound Responses WebSocket handshakes
- release: update version files for v0.7.157, bump to next dev version


## [v0.7.157] - 2026-09-06

### Changed
- feat(router): add GPT-6 Astra to Copilot and OpenAI defaults
- release: update version files for v0.7.156, bump to next dev version


## [v0.7.156] - 2026-09-04

### Changed
- fix(router): fall back after provider quota exhaustion
- release: update version files for v0.7.155, bump to next dev version


## [v0.7.155] - 2026-09-03

### Changed
- feat(router): add GPT-6 Astra to Codex defaults
- release: update version files for v0.7.154, bump to next dev version


## [v0.7.154] - 2026-09-03

### Changed



## [v0.7.152] - 2026-09-03

### Changed
- fix(llm): bump Claude Code OAuth user agent
- release: update version files for v0.7.151, bump to next dev version


## [v0.7.151] - 2026-09-03

### Changed
- feat(router): add Claude Fable 5.1 support
- release: update version files for v0.7.150, bump to next dev version


## [v0.7.150] - 2026-08-31

### Changed
- fix(router): stop replaying exhausted output requests
- release: update version files for v0.7.149, bump to next dev version


## [v0.7.149] - 2026-08-31

### Changed
- fix(llm): strip Codex Priority from Anthropic requests
- release: update version files for v0.7.148, bump to next dev version


## [v0.7.148] - 2026-08-30

### Changed
- fix(cache): keep cache identity deterministic
- release: update version files for v0.7.147, bump to next dev version


## [v0.7.147] - 2026-08-30

### Changed
- feat(cache): expose prompt cache context identity
- chore(models): store the models.dev snapshot pretty-printed
- release: update version files for v0.7.146, bump to next dev version


## [v0.7.146] - 2026-08-26

### Changed
- feat(router): add z.ai GLM-5.3-Flash
- release: update version files for v0.7.145, bump to next dev version


### Added
- z.ai **GLM-5.3-Flash** on `:zai`, `:zai-coding`, and `:zai-coding-plan`: the first curated default, native vision, 1M context, fast routing, `low`/`high`/`max` effort, the deliberate 32768 agentic output cap, and stable retail list pricing. The temporary launch discount is intentionally excluded so budget accounting stays correct after it ends.

## [v0.7.145] - 2026-08-26

### Changed
- fix(network): preserve first-byte timeout classification
- fix(llm): bypass oversized Codex websocket replays
- docs(llm): complete Codex session checklist
- release: update version files for v0.7.144, bump to next dev version


### Changed
- fix(network): preserve first-byte timeout precedence and classification across public ask paths

## [v0.7.144] - 2026-08-26

### Changed
- fix(llm): abort poisoned Codex streams promptly
- release: update version files for v0.7.143, bump to next dev version


## [v0.7.143] - 2026-08-25

### Changed
- feat(llm): complete Codex session transport parity
- release: update version files for v0.7.142, bump to next dev version


## [v0.7.142] - 2026-08-25

### Changed
- fix(network): propagate first-byte timeout through asks
- release: update version files for v0.7.141, bump to next dev version


## [v0.7.141] - 2026-08-25

### Changed
- feat(network): expose first-byte timeout policy
- release: update version files for v0.7.140, bump to next dev version

## [v0.7.140] - 2026-08-25

### Changed
- fix(llm): restart safe stalls before provider fallback
- release: update version files for v0.7.139, bump to next dev version


## [v0.7.139] - 2026-08-25

### Changed
- fix(llm): rewind a forgotten cursor instead of failing the turn
- release: update version files for v0.7.138, bump to next dev version


## [v0.7.138] - 2026-08-24

### Changed
- fix(llm): watch model progress on the websocket transport too
- release: update version files for v0.7.137, bump to next dev version


## [v0.7.137] - 2026-08-24

### Changed
- fix(llm): keep reasoning boundaries on the websocket path
- release: update version files for v0.7.136, bump to next dev version


## [v0.7.136] - 2026-08-24

### Changed
- fix(llm): recover streams without model progress
- release: update version files for v0.7.135, bump to next dev version


## [v0.7.135] - 2026-08-23

### Changed
- fix(llm): give routed transients one retry owner
- release: update version files for v0.7.134, bump to next dev version


## [v0.7.134] - 2026-08-23

### Changed
- fix(llm): retry nested Responses server errors
- release: update version files for v0.7.133, bump to next dev version


## [v0.7.133] - 2026-08-22

### Changed
- fix(llm): preserve sockets across history resets
- release: update version files for v0.7.132, bump to next dev version


## [v0.7.132] - 2026-08-22

### Changed
- fix(llm): stop reading the Responses reasoning config as thinking
- release: update version files for v0.7.131, bump to next dev version


## [v0.7.131] - 2026-08-22

### Changed
- chore(format): adopt shared zprint rules, drop clojure-lsp
- release: update version files for v0.7.130, bump to next dev version


## [v0.7.130] - 2026-08-22

### Changed
- fix(llm): gate a session delta's cache markers by endpoint
- release: update version files for v0.7.129, bump to next dev version


## [v0.7.129] - 2026-08-22

### Changed
- fix(llm): stop sending cache breakpoints Codex refuses
- release: update version files for v0.7.128, bump to next dev version


## [v0.7.128] - 2026-08-21

### Changed
- feat(llm): reuse Codex socket across model switches
- feat(llm): prewarm Codex sessions and surface limits
- feat(llm): match Codex websocket retry and sticky fallback
- fix(llm): fall back to HTTP when a session socket cannot open
- fix(llm): retry a rate limit that arrives over the Codex socket
- fix(llm): reconnect on a wrapped WebSocket send failure
- fix(llm): clean up failed WebSocket operations
- release: update version files for v0.7.127, bump to next dev version


## [v0.7.127] - 2026-08-21

### Changed
- feat(llm): add stateful Codex sessions
- fix(llm): reuse prior-turn OpenAI cache prefixes
- release: update version files for v0.7.126, bump to next dev version


### Fixed
- Reuse complete prior-turn prefixes on GPT-5.6 Responses with rolling explicit cache breakpoints.
## [v0.7.126] - 2026-08-20

### Changed
- feat(router): rename quick reasoning effort to low
- release: update version files for v0.7.125, bump to next dev version


### Changed
- Rename the lowest abstract reasoning effort from `:quick` to `:low`.
## [v0.7.125] - 2026-08-20

### Changed
- fix(gateway): always strip strict tool fields
- release: update version files for v0.7.124, bump to next dev version


## [v0.7.124] - 2026-08-19

### Changed
- fix(llm): collapse Responses composite tool ids on the chat wire
- release: update version files for v0.7.123, bump to next dev version


## [v0.7.123] - 2026-08-17

### Changed
- fix(router): let the descriptor honor the preference it is shown


## [v0.7.120] - 2026-08-17

### Changed
- fix(router): decide vision per provider, not per model name
- release: update version files for v0.7.119, bump to next dev version


## [v0.7.119] - 2026-08-17

### Changed
- feat(router): make :capabilities a routing filter callers can require
- feat(router): curate glm-5v-turbo on the z.ai coding plan
- release: update version files for v0.7.118, bump to next dev version


## [v0.7.118] - 2026-08-17

### Changed
- feat(llm): bound the wait for a stream's first byte at 120s
- release: update version files for v0.7.117, bump to next dev version


## [v0.7.117] - 2026-08-14

### Changed
- feat(router): map :reasoning 1:1 onto GLM's low/high/max rungs
- feat(router): add z.ai GLM-5.3 across every z.ai surface
- release: update version files for v0.7.116, bump to next dev version


### Added
- z.ai **GLM-5.3** on every z.ai surface (`:zai`, `:zai-coding`, `:zai-coding-plan`): curated as the first default model, 1M context, the deliberate 32768 agentic output cap, GLM's `:json-object-mode?` prose-leak guard, and retail GLM-5.2 rates. models.dev lists GLM-5.3 under the coding-plan providers only — not yet under retail `zai` — so svar's overlay is the sole source of its pricing, context and effort rungs.
- `:reasoning` now maps 1:1 onto GLM's own effort rungs on every `:zai-effort` row: `:quick` → `low`, `:balanced` → `high`, `:deep` → `max`. `low` is sent only when models.dev advertises it for the exact model — GLM-5.3 does, GLM-5.2 does not — because z.ai answers an effort a model does not know with its heavy `max` default, so a row selling nothing below `high` still answers `:quick` by disabling thinking.
- `:reasoning-effort` accepts the exact rung `"low"` alongside `"high"` and `"max"`, still catalog-gated per model, so GLM-5.3's light rung is reachable from the exact provider-native API too.

## [v0.7.116] - 2026-08-14

### Changed
- Record why a provider failure was not retried
- release: update version files for v0.7.115, bump to next dev version


## [v0.7.115] - 2026-08-12

### Changed
- Never let a reasoning level mean "do not think"
- release: update version files for v0.7.114, bump to next dev version


### Fixed
- An abstract reasoning level never turns thinking OFF: clamping down now stops at the weakest rung that still thinks, so the rows selling reasoning as on/off (`["none" "high"]` — Mistral Medium, GLM-5.2 on several gateways — and `["minimal" "high"]` on the Gemini image rows) answer `:quick` / `:balanced` with `high` instead of `none`. A row advertising no thinking rung at all now omits the field entirely rather than disabling reasoning, and a Claude row in that shape keeps the `display: "summarized"` opt-in

## [v0.7.114] - 2026-08-12

### Changed
- Send only the effort models.dev says the model sells
- release: update version files for v0.7.113, bump to next dev version


### Changed
- Every reasoning effort svar sends is now a value models.dev advertises for that exact model: `:deep` names the CEILING and is clamped to the strongest advertised rung (`max` on GPT-5.6 and Claude Opus 5, `high` on the o-series / GPT-5.1 / rows that stop there), `:quick` and `:balanced` are clamped the same way, and a model the catalog knows nothing about still gets the evidence-free `high` ceiling
- Adaptive vs manual Claude thinking is read from the catalog instead of guessed from the model NAME: an `effort`-only row is adaptive, a `budget_tokens`-only row is manual, and only a row advertising both (Opus 4.5 / 4.6 / Sonnet 4.6, where `effort` predates adaptive thinking) falls back to the name pattern
- `resolve-reasoning-effort` sends the adaptive `thinking` block only to families that take it; a model with `output_config.effort` but no adaptive thinking (Opus 4.5) now gets the effort alone

## [v0.7.113] - 2026-08-12

### Changed
- Claude adaptive thinking climbs Anthropic's own effort ladder (`:quick` low, `:balanced` high — the API default —, `:deep` max) instead of borrowing the OpenAI `reasoning_effort` column, which pinned `:balanced` one rung BELOW the default and `:deep` merely AT it
- A level-less Claude adaptive request still sends `thinking: {type "adaptive", display "summarized"}`, so Opus 5 / Sonnet 5 / Fable 5 stop falling back to their own `display: "omitted"` default (thinking blocks with an empty `thinking` field and no `thinking_delta` events)

## [v0.7.112] - 2026-08-11

### Changed
- Classify Anthropic refusals and auto-switch to a fallback model
- release: update version files for v0.7.111, bump to next dev version


### Added
- Classify Anthropic `stop_reason: refusal` as typed `:svar.llm/refusal` (never resend-eligible) carrying `stop_details` category + explanation
- `ask-code!` `:refusal-fallbacks` — automatically switch a refused request to a caller-named fallback model (Opus 5 → Opus 4.8), with `:on-refusal-fallback` and `:refusal-recovered`
- Server-side refusal fallback: auto-attach the `server-side-fallback-2026-07-01` beta header when `:extra-body` carries `:fallbacks`
- Map `model_context_window_exceeded` to the max-tokens family and `pause_turn` to a clean stop, so neither is blind-retried as an empty reply

## [v0.7.111] - 2026-08-10

### Changed
- Give Copilot Claude its own depth back on the native wire
- release: update version files for v0.7.110, bump to next dev version


## [v0.7.110] - 2026-08-10

### Changed
- Pin the SEAT, because the catalog a company buys is inherited
- Stamp what a model's WIRE can take, so callers stop guessing
- release: update version files for v0.7.109, bump to next dev version


## [v0.7.109] - 2026-08-07

### Changed



### Changed
- Wait two minutes for the first token and retry the request elsewhere

## [v0.7.107] - 2026-08-07

### Changed
- Never let the transport compress an SSE stream
- release: update version files for v0.7.106, bump to next dev version

## [v0.7.106] - 2026-08-07

### Changed
- Honor a provider's declared retry cooldown
- release: update version files for v0.7.105, bump to next dev version


## [v0.7.105] - 2026-08-07

### Changed
- Canonicalize the mid-stream overload retry ladder
- Deepen and announce the same-provider overload retry ladder
- release: update version files for v0.7.104, bump to next dev version


## [v0.7.104] - 2026-08-06

### Changed
- Classify exhausted provider attempts
- release: update version files for v0.7.103, bump to next dev version


## [v0.7.103] - 2026-08-06

### Changed
- Treat Anthropic extra-usage exhaustion as terminal
- release: update version files for v0.7.102, bump to next dev version


## [v0.7.102] - 2026-08-06

### Changed
- Add GPT-5.6 Luna to OpenAI Codex
- Format router alignment and tidy AGENTS guidance
- release: update version files for v0.7.101, bump to next dev version
- release: update version files for v0.7.100, bump to next dev version


## [v0.7.101] - 2026-08-06

### Changed
- Format router alignment and tidy AGENTS guidance


## [v0.7.100] - 2026-08-03

### Changed
- Send per-tool strict sampling to Anthropic and the OpenAI wires
- release: update version files for v0.7.99, bump to next dev version


## [v0.7.99] - 2026-08-03

### Changed
- Parse provider responses as data, never interning wire keys
- release: update version files for v0.7.98, bump to next dev version


## [v0.7.98] - 2026-08-03

### Changed
- Never intern model tool arguments in provider responses
- release: update version files for v0.7.97, bump to next dev version


## [v0.7.97] - 2026-08-03

### Changed
- Decode model tool arguments as strings only
- release: update version files for v0.7.96, bump to next dev version


## [v0.7.96] - 2026-08-02

### Changed
- fix(failure): retry a request the model never saw, even wearing a status
- release: update version files for v0.7.95, bump to next dev version


### Fixed
- fix(failure): retry a request the model never saw, even when it arrives wearing an HTTP status. The shared LiteLLM gateway maps `litellm.Timeout` onto 408 and answers a pre-response socket drop with 502 while the real cause sits in the body, so the exception is never connect-phase typed and `transport-retryable?` cannot see it — one blip ended the turn. `low-level-retry-decision` now also retries a status-bearing `:connect-timeout` or `:transport-drop`; both are `:reached-model? false`, so the replay is side-effect-free. Status-LESS connect failures are unchanged and still go through `transport-retryable?` and its host-health gate. Fixes blockether/vis#68 and #69.
- test(core): point the streaming integration fixture at the model its endpoint actually serves. `make-integration-router` hardcoded `gpt-4o` while the Blockether-One env vars route to a GLM-catalog proxy, which answers that name with reasoning and no structured content — both streaming integration tests failed `./verify.sh` with `Provider unavailable`, a fixture mismatch that masked real regressions. The endpoint now picks its own model (`glm-5.1` for the proxy keys, `gpt-4o` for a plain OpenAI key).

## [v0.7.95] - 2026-08-01

### Changed
- release: republish the 0.7.93 tree as 0.7.95
- release: update version files for v0.7.93, bump to next dev version
- refactor(router): size images from their header bytes, not javax.imageio


### Fixed
- release(0.7.95): `0.7.94` was tagged and deployed concurrently from the commit *before* the `javax.imageio` removal, so the higher version number carried strictly LESS than `0.7.93` and anyone resolving the newest svar lost `ImageHeader`. `0.7.95` re-publishes the `0.7.93` tree so the newest version is again a superset. Nothing to do for consumers other than pinning `0.7.95` (or staying on `0.7.93`); `0.7.94` is best avoided.

## [v0.7.93] - 2026-08-01

### Changed
- refactor(router): size images from their header bytes, not javax.imageio
- fix(llm): key the prefix cache per conversation and log the cache outcome
- release: update version files for v0.7.91, bump to next dev version
- refactor(failure): centralize retry and fallback policy
- release: update version files for v0.7.90, bump to next dev version
- fix(failure): do not retry expired credentials
- release: update version files for v0.7.89, bump to next dev version
- fix(llm): self-heal gateway-injected strict/additionalProperties in tool schemas
- fix(llm): name the tool behind a gateway-injected strict/additionalProperties rejection
- refactor(failure): own the stateless-item retry policy in failure, not llm
- release: update version files for v0.7.88, bump to next dev version
- release: update version files for v0.7.87, bump to next dev version
- feat(responses): stateless replay for gateways that cannot resolve server-minted item ids
- release: update version files for v0.7.86, bump to next dev version
- fix(failure): treat every quota/credit/budget wall as a hard error
- release: update version files for v0.7.85, bump to next dev version
- feat(failure): consolidate all transport/provider failure handling into internal.failure
- release: update version files for v0.7.84, bump to next dev version
- feat: refresh current GitHub Copilot models
- Trim repository agent guidance
- Streamline agent guidance
- release: update version files for v0.7.83, bump to next dev version
- fix(llm): normalize restored canonical content blocks
- release: update version files for v0.7.82, bump to next dev version
- fix: normalize context overflow and Codex requests
- release: update version files for v0.7.81, bump to next dev version
- fix(router): fail over revoked provider credentials
- release: update version files for v0.7.80, bump to next dev version
- fix(router): fall back after stream watchdog timeouts
- release: update version files for v0.7.79, bump to next dev version
- Merge remote-tracking branch 'origin/main'
- fix(streaming): enforce Responses semantic timeout
- release: update version files for v0.7.78, bump to next dev version
- fix(streaming): disable the semantic watchdog on the Responses api-style
- release: update version files for v0.7.77, bump to next dev version
- feat(router): add claude-opus-5, prefer it over opus-4-8; refresh models.dev
- release: update version files for v0.7.76, bump to next dev version
- perf(streaming): replace per-request watchdog threads with one shared scheduler
- release: update version files for v0.7.75, bump to next dev version
- fix(streaming): identify native calls before argument deltas
- release: update version files for v0.7.74, bump to next dev version
- fix(router): remove synthetic RPM and TPM gates
- release: update version files for v0.7.73, bump to next dev version
- fix(llm): retry JDK-25 message-less ConnectException only for proven-healthy hosts
- release: update version files for v0.7.72, bump to next dev version
- test(llm): cover mid-stream 529/overloaded retry guard
- release: update version files for v0.7.71, bump to next dev version
- fix(llm): gate status/message retries on stream-output-started?
- release: update version files for v0.7.70, bump to next dev version
- fix(router,llm): retry statusless/wrapper/gRPC transient errors by message text
- release: update version files for v0.7.69, bump to next dev version
- fix(llm): map mid-stream SSE error :type + opencode/anthropic codes to transient status
- release: update version files for v0.7.68, bump to next dev version
- fix(router,llm): retry all transient errors same-provider, not just 429; align classifier with pi
- release: update version files for v0.7.67, bump to next dev version
- feat(router): derive :vision from models.dev image modality; refresh catalog
- release: update version files for v0.7.66, bump to next dev version
- chore(test): bump lazytest 1.9.1 -> 2.0.0
- fix(llm): surface provider stream failures and separate reasoning summaries across items
- release: update version files for v0.7.65, bump to next dev version
- fix(tools): name rejected tool schemas
- release: update version files for v0.7.64, bump to next dev version
- test(llm): verify large tool argument fidelity
- fix(llm): restore Graal-safe resend math
- release: update version files for v0.7.63, bump to next dev version
- feat(llm): transparently re-send empty replies to the same model
- release: update version files for v0.7.62, bump to next dev version
- fix(llm): treat Responses-API "completed" status as clean stop in empty-reply-anomaly-type
- release: update version files for v0.7.61, bump to next dev version
- feat(reasoning): add provider-native effort routing
- release: update version files for v0.7.60, bump to next dev version
- refactor(router): slim anthropic/zai overlays to catalog deltas + refresh models.dev
- release: update version files for v0.7.59, bump to next dev version
- feat(router,ratelimit): catalog gpt-5.6-terra + surface provider quota-reset clock
- release: update version files for v0.7.58, bump to next dev version
- fix(llm): catch raw InterruptedException on pre-headers stream path
- release: update version files for v0.7.57, bump to next dev version
- fix(llm): never retry svar's own watchdog/cancel stream aborts
- release: update version files for v0.7.56, bump to next dev version
- feat(router): surface claude-fable-5 + add gpt-5.6-sol (openai-codex)
- feat(router): add claude-sonnet-5 (anthropic wire) + refresh models.dev catalog
- fix(llm) drops unreplayable gh copilot gpt ids
- release: update version files for v0.7.55, bump to next dev version
- fix(router): surface single-provider failure as :provider-unavailable, not fleet exhaustion
- release: update version files for v0.7.54, bump to next dev version
- fix(llm): drop hallucinated sdk-cli billing headers on Claude OAuth path
- release: update version files for v0.7.53, bump to next dev version
- fix(llm): bump claude-cli-version to 2.1.202 for accurate billing attribution
- release: update version files for v0.7.52, bump to next dev version
- fix: OpenAI Responses id<=64, zai native anthropic wire (drop XML), Claude OAuth billing attribution
- release: update version files for v0.7.51, bump to next dev version
- fix(llm): clamp decoded OpenAI Responses reasoning item ids to <=64 chars
- release: update version files for v0.7.49, bump to next dev version
- release: update changelog and VERSION for v0.7.49
- fix(mistral): strip per-message :model and fill curated default models
- release: update version files for v0.7.48, bump to next dev version
- fix(llm): retry pre-response "received no bytes" socket drops
- release: update version files for v0.7.47, bump to next dev version
- Update changelog for Mistral provider
- Add Mistral provider
- release: update version files for v0.7.46, bump to next dev version
- fix(llm): translate canonical image_url blocks to native image on anthropic wire
- chore(lint): clear baseline lint, boxed math, and dead test helpers
- docs(readme): document native tool-calling ask-code!, drop deleted fence API
- fix(spec): canonicalize keyword enum values in validate-data
- release: update version files for v0.7.45, bump to next dev version
- feat(router): attach per-provider :attempts to all-providers-exhausted
- release: update version files for v0.7.44, bump to next dev version
- fix(llm): a clean end_turn/stop with empty text is a legit completion, not an error
- fix(gemini): tool-result uses {output}/{error} per Gemini 3 contract
- release: update version files for v0.7.42, bump to next dev version
- fix(tools): pi-faithful tool-call handling — orphans, is_error, id-norm, Responses composite ids
- fix(replay): guard cross-model reasoning replay + skip aborted turns (match pi)
- release: update version files for v0.7.41, bump to next dev version
- release: update version files for v0.7.40, bump to next dev version
- feat(streaming): surface tool-call argument deltas as :tool-input (live code)
- release: update version files for v0.7.39, bump to next dev version
- release: update version files for v0.7.38, bump to next dev version
- fix(responses): tag input message items with :type "message" (Codex 400)
- release: update version files for v0.7.36, bump to next dev version
- fix(router): tolerant dotted/dashed model lookup (fixes Claude-on-Copilot 404)
- test: blank env vars must gate live tests OFF (not run against empty key)
- test(router): fix stale anthropic-coding-plan default-model expectation
- release: update version files for v0.7.35, bump to next dev version
- feat(reasoning): glm-5.2 :quick disables thinking (no light effort rung)
- release: update version files for v0.7.33, bump to next dev version
- fix: ship version at namespaced svar/VERSION (avoid classpath VERSION collision)
- release: update version files for v0.7.32, bump to next dev version
- refactor: remove dead fence machinery (Java + code-tail-pointer)
- feat(tools): native tool calling across all wires; remove ask-code! fences
- feat(router): GLM-5.2 reasoning effort + provider defaults single-source
- release: update version files for v0.7.31, bump to next dev version
- release: update version files for v0.7.30, bump to next dev version
- fix(copilot): route Claude through native Anthropic /v1/messages
- release: update version files for v0.7.29, bump to next dev version
- fix(responses): make response.incomplete a retryable hard error (Codex-consistent)
- release: update version files for v0.7.28, bump to next dev version
- fix(responses): soft-finish incomplete-with-content; Ollama/LM Studio → Anthropic wire
- release: update version files for v0.7.27, bump to next dev version
- fix(codes): lenient-block extracts fenced code (drops prose) instead of running it verbatim
- release: update version files for v0.7.26, bump to next dev version
- feat(copilot): apply Copilot auth/headers to ALL github-copilot* ids, every wire
- release: update version files for v0.7.25, bump to next dev version
- fix(router): reasoning body must match the WIRE, not just the model
- release: update version files for v0.7.23, bump to next dev version
- feat(router): GLM → Anthropic wire (anthropic-thinking + bounded output)
- test(llm-cancel): fix stale/flaky cancel-watchdog test to match either-or levers
- fix(llm): surface non-SSE response bodies instead of "Stream ended before terminal marker"
- release: update version files for v0.7.22, bump to next dev version
- fix(llm): self-heal the shared HttpClient (selector manager closed)
- release: update version files for v0.7.21, bump to next dev version
- fix(router): clamp GLM-5 output to 131072 (:output-limit) — was 400ing
- release: update version files for v0.7.20, bump to next dev version
- chore(models): refresh models.dev snapshot — adds glm-5.2 (1M ctx)
- feat(llm): caller-driven streaming cancellation via *cancel-fn*
- release: update version files for v0.7.19, bump to next dev version
- release: update version files for v0.7.18, bump to next dev version
- fix(router): glm-5.2 context is 1M, not 200k
- release: update version files for v0.7.17, bump to next dev version
- feat(router): add z.ai glm-5.2 (mirrors glm-5.1 pricing/context)
- release: update version files for v0.7.16, bump to next dev version
- Revert "fix(llm): lenient reminder forbids transcript fabrication"
- release: update version files for v0.7.15, bump to next dev version
- fix(llm): lenient reminder forbids transcript fabrication
- release: update version files for v0.7.14, bump to next dev version
- fix(llm): surface Anthropic stop_reason in stream finalization
- release: update version files for v0.7.13, bump to next dev version
- fix(llm): reasoning_content echo never leaks foreign thinking signatures
- release: update version files for v0.7.12, bump to next dev version
- release: v0.7.12
- fix(test): swap gpt-5-mini for glm-5-turbo in live Blockether tests
- feat(router): add Claude Fable 5 + Mythos 5, fix adaptive thinking predicate
- release: update version files for v0.7.11, bump to next dev version
- fix(llm): lenient reminder warns against non-ASCII punctuation in code
- release: update version files for v0.7.10, bump to next dev version
- fix(llm): lenient ask-code reminder is pure-code, drops fence talk
- release: update version files for v0.7.9, bump to next dev version
- fix(llm): reassemble multi-part assistant message body verbatim
- release: update version files for v0.7.8, bump to next dev version
- fix(llm): wrap connect-phase failures with a provider-aware message
- chore(ci): bump GitHub Actions to Node 24 runtimes
- release: update version files for v0.7.7, bump to next dev version
- feat(ask-code): add :lenient mode — whole reply IS the code, no fence required
- release: update version files for v0.7.6, bump to next dev version
- fix(llm): retry transient OS/network connection errors
- release: update version files for v0.7.5, bump to next dev version
- fix(llm): pin streaming POST to the HTTP/1.1 shared client
- release: update version files for v0.7.4, bump to next dev version
- fix(router): reasoning is a hint for explicit selection, not a hard gate
- release: update version files for v0.7.3, bump to next dev version
- fix(router): route detected :context into the pre-flight context-overflow check
- release: update version files for v0.7.2, bump to next dev version
- feat(router): LM Studio context auto-detection via native /api/v0/models
- release: update version files for v0.7.1, bump to next dev version
- fix(graal): remove boxed math warnings
- fix(anthropic): drop empty text content blocks in wire serializer
- feat(router): :prefer-providers — declarative ordered provider preference
- feat(router): per-model 400 model_unsupported fallback + provider-pinned optimize
- Exclude unsupported Grok Copilot model
- docs: skip deps.edn block in README doctest; show correct unquoted coordinate
- docs: clarify deps.edn quote is a README-doctest artifact, not for real deps.edn
- release: update version files for v0.7.0, bump to next dev version


### Changed
- refactor(router): read image dimensions from file headers instead of `javax.imageio`, so svar no longer drags the `java.desktop` module (AWT toolkit, fontconfig, image-reader SPI) into token counting or into a GraalVM native image. The header parsing is plain Java (`com.blockether.svar.ImageHeader`, `src/java`): PNG, JPEG, GIF, BMP and WebP (VP8 / VP8L / VP8X) are parsed directly; anything unrecognised, truncated or malformed falls back to the fixed estimate exactly as before.
- fix(llm): the auto-generated `prompt_cache_key` fallback (used only when the caller passes no `:cache-key`) now identifies the CONVERSATION, not just the system prompt: `svar-auto-<sha1(system)>-<sha1(first non-system message)>`. Previously every concurrent session sharing one system prompt hashed to the SAME key — one routing bucket with a per-key request ceiling, so the sessions overflowed it onto cold replicas and evicted each other's prefixes. The same conversation keeps one key for its whole life (appending turns never touches the head). Callers that compact history away should still pass an explicit `:cache-key`.
- feat(llm): new `::cache-outcome` debug log, fired once per completed call with the cache efficiency the provider actually DELIVERED (`:cached-tokens`, `:uncached-tokens`, `:cache-hit-ratio`, `:cache-key`). `::cache-decision` only records what svar asked for, so a degraded server-side prefix cache — stale replica, overflowing key, silently rotated key — was previously invisible in svar's own logs and could only be reconstructed by mining a downstream usage database.

## [v0.7.91] - 2026-07-30

### Changed
- refactor(failure): centralize retry and fallback policy
- release: update version files for v0.7.90, bump to next dev version

## [v0.7.90] - 2026-07-30

### Changed
- fix(failure): do not retry expired credentials
- release: update version files for v0.7.89, bump to next dev version


## [v0.7.89] - 2026-07-29

### Changed
- fix(llm): self-heal gateway-injected strict/additionalProperties in tool schemas
- fix(llm): name the tool behind a gateway-injected strict/additionalProperties rejection
- refactor(failure): own the stateless-item retry policy in failure, not llm
- release: update version files for v0.7.88, bump to next dev version
- release: update version files for v0.7.87, bump to next dev version


## [v0.7.88] - 2026-07-29

### Changed



## [v0.7.87] - 2026-07-29

### Changed
- feat(responses): stateless replay for gateways that cannot resolve server-minted item ids
- release: update version files for v0.7.86, bump to next dev version


### Added
- `:stateless-items? true` on a provider stops replaying SERVER-MINTED OpenAI
  Responses item ids (a `reasoning` item's `rs_…` id + `encrypted_content`, a
  `function_call` item's `fc_…` id). Gateways that load-balance across several
  Azure OpenAI resources cannot resolve an id minted by another replica and
  answer HTTP 400 "the requested item was created under a different Azure
  OpenAI resource" — retrying just hits another replica. The client-owned
  `call_id` always survives, so tool-call pairing is unaffected.
- `failure/item-affinity-error?` names that failure, and the Responses
  transport self-heals: the first such 400 (before any output was streamed)
  marks the host and replays the request statelessly, sticky for the process.

## [v0.7.86] - 2026-07-29

### Changed
- fix(failure): treat every quota/credit/budget wall as a hard error
- release: update version files for v0.7.85, bump to next dev version


### Fixed
- Quota/credit/budget walls are always a HARD failure. `internal.failure` now
  recognises every common phrasing ("budget has been exceeded", "budget
  exceeded", "ExceededBudget/crossed spend", "max budget", "spend limit",
  "insufficient credits/balance/funds", "add credits", "over quota",
  "plan limit reached", "payment required") plus a bare HTTP **402** via the new
  `PROVIDER_LIMIT_STATUS_CODES` / `provider-limit-failure?`. Such a failure
  classifies as `:quota-exhausted` and is non-retryable for `classify`,
  `transient-error?` (router re-route) and `transport-retryable?` (HTTP layer)
  alike, even when the provider dresses it up as a 429.

## [v0.7.85] - 2026-07-29

### Changed
- feat(failure): consolidate all transport/provider failure handling into internal.failure
- release: update version files for v0.7.84, bump to next dev version

## [v0.7.84] - 2026-07-27

### Changed
- feat: refresh current GitHub Copilot models
- Trim repository agent guidance
- Streamline agent guidance
- release: update version files for v0.7.83, bump to next dev version


## [v0.7.84] - 2026-07-27

### Changed
- feat(models): refresh models.dev and make Copilot's GPT-5.6 Luna, Sol, and Terra models first-class Responses models
- chore(copilot): keep the default fleet focused on current Claude 5 and GPT-5.6 models

## [v0.7.83] - 2026-07-26

### Changed
- fix(llm): normalize restored canonical content blocks
- release: update version files for v0.7.82, bump to next dev version


## [v0.7.82] - 2026-07-26

### Changed
- fix: normalize context overflow and Codex requests
- release: update version files for v0.7.81, bump to next dev version


## [v0.7.81] - 2026-07-26

### Changed
- fix(router): fail over revoked provider credentials
- release: update version files for v0.7.80, bump to next dev version


## [v0.7.80] - 2026-07-26

### Changed
- fix(router): fall back after stream watchdog timeouts
- release: update version files for v0.7.79, bump to next dev version
- Merge remote-tracking branch 'origin/main'
- release: update version files for v0.7.78, bump to next dev version


## [v0.7.79] - 2026-07-26

### Changed
- fix(streaming): enforce Responses semantic timeout


## [v0.7.78] - 2026-07-26

### Changed
- fix(streaming): disable the semantic watchdog on the Responses api-style
- release: update version files for v0.7.77, bump to next dev version


## [v0.7.77] - 2026-07-25

### Changed
- feat(router): add claude-opus-5, prefer it over opus-4-8; refresh models.dev
- release: update version files for v0.7.76, bump to next dev version


## [v0.7.76] - 2026-07-23

### Changed
- perf(streaming): replace per-request watchdog threads with one shared scheduler
- release: update version files for v0.7.75, bump to next dev version


## [v0.7.75] - 2026-07-23

### Changed
- fix(streaming): identify native calls before argument deltas
- release: update version files for v0.7.74, bump to next dev version


## [v0.7.74] - 2026-07-22

### Changed
- fix(router): remove synthetic RPM and TPM gates
- release: update version files for v0.7.73, bump to next dev version


## [v0.7.73] - 2026-07-22

### Changed
- fix(llm): retry JDK-25 message-less ConnectException only for proven-healthy hosts
- release: update version files for v0.7.72, bump to next dev version


## [v0.7.72] - 2026-07-21

### Changed
- test(llm): cover mid-stream 529/overloaded retry guard
- release: update version files for v0.7.71, bump to next dev version


## [v0.7.71] - 2026-07-21

### Changed
- fix(llm): gate status/message retries on stream-output-started?
- release: update version files for v0.7.70, bump to next dev version


## [v0.7.70] - 2026-07-21

### Changed
- fix(router,llm): retry statusless/wrapper/gRPC transient errors by message text
- release: update version files for v0.7.69, bump to next dev version


## [v0.7.69] - 2026-07-21

### Changed
- fix(llm): map mid-stream SSE error :type + opencode/anthropic codes to transient status
- release: update version files for v0.7.68, bump to next dev version


## [v0.7.68] - 2026-07-21

### Changed
- fix(router,llm): retry all transient errors same-provider, not just 429; align classifier with pi
- release: update version files for v0.7.67, bump to next dev version


## [v0.7.67] - 2026-07-20

### Changed
- feat(router): derive :vision from models.dev image modality; refresh catalog
- release: update version files for v0.7.66, bump to next dev version


## [v0.7.66] - 2026-07-20

### Changed
- chore(test): bump lazytest 1.9.1 -> 2.0.0
- fix(llm): surface provider stream failures and separate reasoning summaries across items
- release: update version files for v0.7.65, bump to next dev version


## [v0.7.65] - 2026-07-20

### Changed
- fix(tools): name rejected tool schemas
- release: update version files for v0.7.64, bump to next dev version


## [v0.7.64] - 2026-07-20

### Changed
- test(llm): verify large tool argument fidelity
- fix(llm): restore Graal-safe resend math
- release: update version files for v0.7.63, bump to next dev version


## [v0.7.63] - 2026-07-19

### Changed
- feat(llm): transparently re-send empty replies to the same model
- release: update version files for v0.7.62, bump to next dev version


## [v0.7.62] - 2026-07-16

### Changed
- fix(llm): treat Responses-API "completed" status as clean stop in empty-reply-anomaly-type
- release: update version files for v0.7.61, bump to next dev version


## [v0.7.61] - 2026-07-15

### Changed
- feat(reasoning): add provider-native effort routing
- release: update version files for v0.7.60, bump to next dev version


### Added
- feat(reasoning): preserve models.dev `reasoning_options` as normalized
  `:reasoning-options` and expose `resolve-reasoning-effort` for exact,
  catalog-gated provider controls.
- feat(router): accept provider-native `:reasoning-effort "high"|"max"`,
  resolve it for every routed attempt, skip incompatible fallback candidates,
  and attach the successful wire resolution as `:routed/reasoning-effort`.

### Fixed
- fix(zai): send GLM-5.2 effort as `thinking.type=enabled` plus
  `reasoning_effort`, while keeping older GLM models on binary
  `:zai-thinking` behavior. Raw effort bypasses the abstract
  `quick|balanced|deep` API without changing that existing API.

## [v0.7.60] - 2026-07-14

### Changed
- refactor(router): slim anthropic/zai overlays to catalog deltas + refresh models.dev
- release: update version files for v0.7.59, bump to next dev version


### Changed
- refactor(ratelimit)!: rename the `:rate-limit` reset key `:reset-at` →
  `:resets-at-ms` (top-level and every `:windows` sub-map) to match the
  canonical `:resets-at-ms` name vis already uses across every provider's
  limit-window shape. One reset-clock key end-to-end — status renderers read
  `(get-in result [:rate-limit :resets-at-ms])` with zero translation. The key
  was introduced in v0.7.59 and has no external consumers yet, so this is a
  safe pre-adoption rename.
- refactor(router): slim the `:anthropic` and `:zai` `KNOWN_PROVIDER_MODELS`
  overlays down to their true deltas — base pricing/context now flow from the
  models.dev catalog (`internal/modelsdev`), which carries them identically.
  Overlay now keeps ONLY what the catalog can't express: Anthropic's 1-hour
  cache-write tier (`:cache-write-1h`) and svar's ENFORCED `:context` pre-flight
  budget (deliberately below the catalog product/beta window — e.g. 200K vs the
  sonnets' 1M beta); GLM `:json-object-mode?` + the `:output-limit 32768`
  agentic cap. Full pricing stays only for models the catalog lacks (mythos-5,
  sonnet-4, the cloud GLMs) or where it drifts from our metered retail rate
  (sonnet-5). `modelsdev/normalize-model` now surfaces the catalog's single
  `cache_write` under `:cache-write-5m` too, so the slimmed overlay need only add
  the 1h tier. Behavior-preserving: verified every trimmed model resolves to its
  pre-slim context + pricing. No more hand-maintaining numbers models.dev owns.
- chore(models): refresh the bundled `resources/models.dev.json` snapshot
  (152 → 166 providers) via `make refresh-models`.

## [v0.7.59] - 2026-07-14

### Changed
- feat(router,ratelimit): catalog gpt-5.6-terra + surface provider quota-reset clock
- release: update version files for v0.7.58, bump to next dev version

## [v0.7.58] - 2026-07-14

### Changed
- fix(llm): catch raw InterruptedException on pre-headers stream path
- release: update version files for v0.7.57, bump to next dev version


### Added
- feat(router): catalog `gpt-5.6-terra` in the `:openai-codex` overlay
  (`:context 272000`, same tiered pricing as `gpt-5.6-sol`). Without an
  overlay entry svar fell back to `DEFAULT_CONTEXT_LIMIT` (8192), so pre-flight
  checks rejected any real prompt with "model gpt-5.6-terra has 8192 context".
- feat(ratelimit): surface the provider quota-reset clock on `ask!` /
  `ask-code!` results as `:rate-limit {:resets-at-ms <epoch-ms> :remaining :limit
  :windows {...}}`. svar previously discarded every success-response header, so
  status renderers (vis footer, CLI) had no effective reset DATE to show for
  Claude coding-plan or Codex. New `internal.ratelimit` parses both dialects:
  Anthropic's absolute clocks (`anthropic-ratelimit-*-reset` — unix epoch or
  RFC-3339, incl. the coding-plan `-unified-` window) and OpenAI/Codex relative
  Go-durations (`x-ratelimit-reset-*` = now + duration). Response headers are
  now captured into `:http-response :headers` on both streaming and
  non-streaming paths. Returns nil (no key) when a response carries no
  rate-limit headers.

### Fixed
- fix(llm): pre-headers streaming path now catches a RAW `InterruptedException`
  from `HttpClient.send` (the JDK method is declared `throws
  InterruptedException`, so a caller interrupt can escape UNWRAPPED past both
  the `ExceptionInfo` and `IOException` catches). A new
  `reclassify-pre-headers-interrupt!` helper turns our own TTFT/cancel watchdog
  fires into the typed `:svar.core/stream-{ttft-timeout,cancelled}` errors the
  wrapped paths already raise, and propagates a genuinely external interrupt
  verbatim (flag restored). Previously the bare interrupt leaked and downstream
  retry layers misread it as a spurious blip and re-sent, doubling an
  already-elapsed stall (~4min → ~8min hang). Covered by
  `llm-interrupt-reclassify-test`.

## [v0.7.57] - 2026-07-12

### Changed
- fix(llm): never retry svar's own watchdog/cancel stream aborts
- release: update version files for v0.7.56, bump to next dev version


## [v0.7.56] - 2026-07-10

### Changed
- feat(router): surface claude-fable-5 + add gpt-5.6-sol (openai-codex)
- feat(router): add claude-sonnet-5 (anthropic wire) + refresh models.dev catalog
- fix(llm) drops unreplayable gh copilot gpt ids
- release: update version files for v0.7.55, bump to next dev version


### Changed
- fix(llm): drop non-replayable Responses reasoning items with non-rs ids

## [v0.7.55] - 2026-07-07

### Changed
- fix(router): surface single-provider failure as :provider-unavailable, not fleet exhaustion
- release: update version files for v0.7.54, bump to next dev version


## [v0.7.54] - 2026-07-07

### Changed
- fix(llm): drop hallucinated sdk-cli billing headers on Claude OAuth path
- release: update version files for v0.7.53, bump to next dev version


## [v0.7.53] - 2026-07-07

### Changed
- fix(llm): bump claude-cli-version to 2.1.202 for accurate billing attribution
- release: update version files for v0.7.52, bump to next dev version


## [v0.7.53] - 2026-07-09

### Changed
- fix(llm): bump claude-cli-version to 2.1.202 for accurate billing attribution

## [v0.7.52] - 2026-07-07

### Changed
- fix: OpenAI Responses id<=64, zai native anthropic wire (drop XML), Claude OAuth billing attribution
- release: update version files for v0.7.51, bump to next dev version


## [v0.7.51] - 2026-07-07

### Changed
- fix(llm): clamp decoded OpenAI Responses reasoning item ids to <=64 chars
- release: update version files for v0.7.49, bump to next dev version


## [v0.7.49] - 2026-07-06

### Changed
- release: update changelog and VERSION for v0.7.49
- fix(mistral): strip per-message :model and fill curated default models
- release: update version files for v0.7.48, bump to next dev version


## [v0.7.49] - 2026-07-06

### Changed
- fix(mistral): strip per-message :model and fill curated default models

## [v0.7.48] - 2026-07-06

### Changed
- fix(llm): retry pre-response "received no bytes" socket drops
- release: update version files for v0.7.47, bump to next dev version

## [v0.7.47] - 2026-07-05

### Changed
- feat(router): add Mistral provider
- Update changelog for Mistral provider
- Add Mistral provider
- release: update version files for v0.7.46, bump to next dev version

## [v0.7.46] - 2026-07-05

### Changed
- fix(llm): translate canonical image_url blocks to native image on anthropic wire
- chore(lint): clear baseline lint, boxed math, and dead test helpers
- docs(readme): document native tool-calling ask-code!, drop deleted fence API
- fix(spec): canonicalize keyword enum values in validate-data
- release: update version files for v0.7.45, bump to next dev version


## [v0.7.45] - 2026-07-01

### Changed
- feat(router): attach per-provider :attempts to all-providers-exhausted
- release: update version files for v0.7.44, bump to next dev version


## [v0.7.44] - 2026-06-30

### Changed
- fix(llm): a clean end_turn/stop with empty text is a legit completion, not an error
- fix(gemini): tool-result uses {output}/{error} per Gemini 3 contract
- release: update version files for v0.7.42, bump to next dev version


## [v0.7.42] - 2026-06-28

### Changed
- fix(tools): pi-faithful tool-call handling — orphans, is_error, id-norm, Responses composite ids
- fix(replay): guard cross-model reasoning replay + skip aborted turns (match pi)
- release: update version files for v0.7.41, bump to next dev version
- release: update version files for v0.7.40, bump to next dev version


## [v0.7.41] - 2026-06-26

### Changed
- fix(replay): guard cross-model reasoning replay + skip aborted turns (match pi)


## [v0.7.40] - 2026-06-24

### Changed
- feat(streaming): surface tool-call argument deltas as :tool-input (live code)
- release: update version files for v0.7.39, bump to next dev version
- release: update version files for v0.7.38, bump to next dev version


## [v0.7.39] - 2026-06-24

### Changed
- feat(streaming): surface tool-call argument deltas as :tool-input (live code)


## [v0.7.38] - 2026-06-23

### Changed
- fix(responses): tag input message items with :type "message" (Codex 400)
- release: update version files for v0.7.36, bump to next dev version


## [v0.7.36] - 2026-06-23

### Changed
- fix(router): tolerant dotted/dashed model lookup (fixes Claude-on-Copilot 404)
- test: blank env vars must gate live tests OFF (not run against empty key)
- test(router): fix stale anthropic-coding-plan default-model expectation
- release: update version files for v0.7.35, bump to next dev version


## [v0.7.35] - 2026-06-23

### Changed
- feat(reasoning): glm-5.2 :quick disables thinking (no light effort rung)
- release: update version files for v0.7.33, bump to next dev version


## [v0.7.33] - 2026-06-22

### Changed
- fix: ship version at namespaced svar/VERSION (avoid classpath VERSION collision)
- release: update version files for v0.7.32, bump to next dev version


## [v0.7.32] - 2026-06-21

### Changed
- refactor: remove dead fence machinery (Java + code-tail-pointer)
- feat(tools): native tool calling across all wires; remove ask-code! fences
- feat(router): GLM-5.2 reasoning effort + provider defaults single-source
- release: update version files for v0.7.31, bump to next dev version
- release: update version files for v0.7.30, bump to next dev version


## [v0.7.31] - 2026-06-18

### Changed
- feat(router): GLM-5.2 reasoning effort + provider defaults single-source


## [v0.7.30] - 2026-06-16

### Changed
- fix(copilot): route Claude through native Anthropic /v1/messages
- release: update version files for v0.7.29, bump to next dev version


## [v0.7.29] - 2026-06-15

### Changed
- fix(responses): make response.incomplete a retryable hard error (Codex-consistent)
- release: update version files for v0.7.28, bump to next dev version


## [v0.7.28] - 2026-06-15

### Changed
- fix(responses): soft-finish incomplete-with-content; Ollama/LM Studio → Anthropic wire
- release: update version files for v0.7.27, bump to next dev version


## [v0.7.27] - 2026-06-15

### Changed
- fix(codes): lenient-block extracts fenced code (drops prose) instead of running it verbatim
- release: update version files for v0.7.26, bump to next dev version


## [v0.7.26] - 2026-06-15

### Changed
- feat(copilot): apply Copilot auth/headers to ALL github-copilot* ids, every wire
- release: update version files for v0.7.25, bump to next dev version


## [v0.7.25] - 2026-06-15

### Changed
- fix(router): reasoning body must match the WIRE, not just the model
- release: update version files for v0.7.23, bump to next dev version


## [v0.7.23] - 2026-06-15

### Changed
- feat(router): GLM → Anthropic wire (anthropic-thinking + bounded output)
- test(llm-cancel): fix stale/flaky cancel-watchdog test to match either-or levers
- fix(llm): surface non-SSE response bodies instead of "Stream ended before terminal marker"
- release: update version files for v0.7.22, bump to next dev version


## [v0.7.22] - 2026-06-14

### Changed
- fix(llm): self-heal the shared HttpClient (selector manager closed)
- release: update version files for v0.7.21, bump to next dev version


## [v0.7.21] - 2026-06-14

### Changed
- fix(router): clamp GLM-5 output to 131072 (:output-limit) — was 400ing
- release: update version files for v0.7.20, bump to next dev version


## [v0.7.20] - 2026-06-14

### Changed
- chore(models): refresh models.dev snapshot — adds glm-5.2 (1M ctx)
- feat(llm): caller-driven streaming cancellation via *cancel-fn*
- release: update version files for v0.7.19, bump to next dev version
- release: update version files for v0.7.18, bump to next dev version


## [v0.7.19] - 2026-06-14

### Changed
- feat(llm): caller-driven streaming cancellation via *cancel-fn*


## [v0.7.18] - 2026-06-13

### Changed
- fix(router): glm-5.2 context is 1M, not 200k
- release: update version files for v0.7.17, bump to next dev version


## [v0.7.17] - 2026-06-13

### Changed
- feat(router): add z.ai glm-5.2 (mirrors glm-5.1 pricing/context)
- release: update version files for v0.7.16, bump to next dev version


## [v0.7.16] - 2026-06-12

### Changed
- Revert "fix(llm): lenient reminder forbids transcript fabrication"
- release: update version files for v0.7.15, bump to next dev version


## [v0.7.15] - 2026-06-12

### Changed
- fix(llm): lenient reminder forbids transcript fabrication
- release: update version files for v0.7.14, bump to next dev version


## [v0.7.14] - 2026-06-12

### Changed
- fix(llm): surface Anthropic stop_reason in stream finalization
- release: update version files for v0.7.13, bump to next dev version


## [v0.7.13] - 2026-06-12

### Changed
- fix(llm): reasoning_content echo never leaks foreign thinking signatures
- release: update version files for v0.7.12, bump to next dev version


## [v0.7.12] - 2026-06-10

### Changed
- release: v0.7.12
- fix(test): swap gpt-5-mini for glm-5-turbo in live Blockether tests
- feat(router): add Claude Fable 5 + Mythos 5, fix adaptive thinking predicate
- release: update version files for v0.7.11, bump to next dev version


## [v0.7.12] - 2026-06-10

### Added
- feat(router): add Claude Fable 5 + Mythos 5 model traits, pricing, and adaptive thinking support

### Changed
- fix(router): extend anthropic-adaptive-thinking-model? regex for fable-5 / mythos-5 (reject budget_tokens)
- fix(test): swap gpt-5-mini for glm-5-turbo in live Blockether tests (quota exhaustion)
- chore: refresh models.dev catalog snapshot

## [v0.7.11] - 2026-06-08

### Changed
- fix(llm): lenient reminder warns against non-ASCII punctuation in code
- release: update version files for v0.7.10, bump to next dev version


## [v0.7.10] - 2026-06-08

### Changed
- fix(llm): lenient ask-code reminder is pure-code, drops fence talk
- release: update version files for v0.7.9, bump to next dev version


## [v0.7.9] - 2026-06-08

### Changed
- fix(llm): reassemble multi-part assistant message body verbatim
- release: update version files for v0.7.8, bump to next dev version


## [v0.7.8] - 2026-06-07

### Changed
- fix(llm): wrap connect-phase failures with a provider-aware message
- chore(ci): bump GitHub Actions to Node 24 runtimes
- release: update version files for v0.7.7, bump to next dev version


## [v0.7.7] - 2026-06-07

### Changed
- feat(ask-code): add :lenient mode — whole reply IS the code, no fence required
- release: update version files for v0.7.6, bump to next dev version


## [v0.7.6] - 2026-06-06

### Changed
- fix(llm): retry transient OS/network connection errors
- release: update version files for v0.7.5, bump to next dev version


## [v0.7.5] - 2026-06-06

### Changed
- fix(llm): pin streaming POST to the HTTP/1.1 shared client
- release: update version files for v0.7.4, bump to next dev version


## [v0.7.4] - 2026-06-06

### Changed
- fix(router): reasoning is a hint for explicit selection, not a hard gate
- release: update version files for v0.7.3, bump to next dev version


## [v0.7.3] - 2026-06-06

### Changed
- fix(router): route detected :context into the pre-flight context-overflow check
- release: update version files for v0.7.2, bump to next dev version


## [v0.7.2] - 2026-06-06

### Changed
- feat(router): LM Studio context auto-detection via native /api/v0/models
- release: update version files for v0.7.1, bump to next dev version


## [v0.7.1] - 2026-06-03

### Changed
- fix(graal): remove boxed math warnings
- fix(anthropic): drop empty text content blocks in wire serializer
- feat(router): :prefer-providers — declarative ordered provider preference
- feat(router): per-model 400 model_unsupported fallback + provider-pinned optimize
- Exclude unsupported Grok Copilot model
- docs: skip deps.edn block in README doctest; show correct unquoted coordinate
- docs: clarify deps.edn quote is a README-doctest artifact, not for real deps.edn
- release: update version files for v0.7.0, bump to next dev version


## [v0.7.0] - 2026-05-29

### Changed
- refactor!: structured-core only — remove agent-shaped pipelines (BREAKING)
- Fix four verified critical defects found in full review
- Fix GLM empty-content flake; o200k fallback + Anthropic exact pre-flight counts
- Add Claude Opus 4.8 model metadata
- Avoid retry after streamed reasoning
- Retry transient streaming provider failures
- release: update version files for v0.6.1, bump to next dev version


## [v0.6.1] - 2026-05-26

### Changed
- release: v0.6.1 — republish from main (v0.6.0 jar was built from stale main)
- Phase A — canonical usage shape: INCLUSIVE :input-tokens + details split (BREAKING)
- Phase 0 — auto-generate :cache-key for OpenAI-style when caller omits (S7)
- Phase 0 — auto-cache by default + fix 6 cache-related bugs (BREAKING)
- release: update version files for v0.6.0, bump to next dev version
- release: update version files for v0.6.0, bump to next dev version


## [v0.6.1] - 2026-05-26

### Fixed — v0.6.0 jar was published from stale main

No functional changes vs the v0.6.0 tag content. The CI release
workflow uploaded a jar built from the pre-Phase-0 main branch
(`resources/VERSION 0.5.11`), so `svar-0.6.0.jar` on Clojars does
NOT contain the Phase 0 / Phase A code described in the v0.6.0
changelog entry below. v0.6.1 republishes from main now that the
cherry-picked Phase 0 + Phase A commits actually landed on main.

## [v0.6.0] - 2026-05-26

### Changed
- release: v0.6.0 — canonical usage shape + auto-cache by default (BREAKING)
- Phase A — canonical usage shape: INCLUSIVE :input-tokens + details split (BREAKING)
- Phase 0 — auto-generate :cache-key for OpenAI-style when caller omits (S7)
- Phase 0 — auto-cache by default + fix 6 cache-related bugs (BREAKING)
- release: update version files for v0.5.10, bump to next dev version


## [v0.6.0] - 2026-05-26

### Changed
- release: v0.6.0 — canonical usage shape + auto-cache by default (BREAKING)
- Phase A — canonical usage shape: INCLUSIVE :input-tokens + details split (BREAKING)
- Phase 0 — auto-generate :cache-key for OpenAI-style when caller omits (S7)
- Phase 0 — auto-cache by default + fix 6 cache-related bugs (BREAKING)


## [v0.5.10] - 2026-05-26

### Changed
- release: v0.5.10 — fence parser tolerates trailing junk on bare closers
- fence parser: bare closer with trailing junk closes the block
- release: v0.5.9 — http-error message never nil/blank
- llm: never throw http-error with nil message
- release: v0.5.8 — fence parser nests inner lang-tagged samples
- fence parser: nest inner lang-tagged samples inside open block
- release: update version files for v0.5.7, bump to next dev version


## [v0.5.10] - 2026-05-26

### Fixed
- fence parser: bare closer with trailing junk on the same line now
  closes the block. Tagged openers stay strict. Fixes Vis session
  b94052f0 where a model emitted `` ```        -   -       `` after a
  clean closer; the line slipped past the classifier, leaked into the
  body, then edamame read the bare ` ``` ` as three nested syntax-quote
  reader macros wrapping the trailing junk → ~1 KB
  `(clojure.core/sequence (clojure.core/seq …))` macroexpansion that
  froze the Vis TUI for ~870 ms per zprint pass.

## [v0.5.9] - 2026-05-23

### Fixed
- llm: `http-error-message` helper guarantees the `:svar.core/http-error`
  ex-info's message is never nil/blank. babashka's HttpClient can
  surface low-level exceptions (stream finalisation, connection edge)
  with nil message; svar used to pipe that straight into
  `anomaly/fault!`, producing `ExceptionInfo: null` traces with
  `:com.blockether.anomaly.core/message nil` and no actionable signal
  for downstream consumers (Vis conv c8dc39b1).

## [v0.5.8] - 2026-05-23

### Fixed
- fence parser: nest inner lang-tagged samples inside open block. Fixes
  Vis conv 11d4f817 / t12/i1 where a `(done {:answer "…```clojure
  (deftest …) ```…"})` form was torn by the inner sample's bare
  ` ``` ` closing the outer `` ```clojure `` fence early. Outer block
  now closes only when nesting depth returns to zero.

## [v0.5.7] - 2026-05-23

### Changed
- router: fallback on empty stream truncation
- build-request-body: SVAR_DISABLE_REASONING_ECHO escape hatch + drop ineffective last-N knob
- router + llm: catalog-key resolver, server-managed reasoning, max-tokens-exceeded, fallback fixes, stream trace
- release: update version files for v0.5.6, bump to next dev version


## [v0.5.6] - 2026-05-20

### Changed
- fix(ask-code): require exactly one fenced code block
- release: update version files for v0.5.5, bump to next dev version


## [v0.5.5] - 2026-05-20

### Changed
- chore: release v0.5.5
- feat(ask-code!): surface :all-blocks/:saw-fence?/:malformed?; minimise tail pointer
- release: update version files for v0.5.4, bump to next dev version


## [v0.5.5] - 2026-05-19

### Added
- `ask-code!` / `ask-code!*` return maps and `:done? true` chunks now
  carry three extra observation keys alongside the existing
  `:blocks`:
  - `:all-blocks`  — the pre-`select-blocks` vec (every fence
    extracted, regardless of lang); callers diagnose wrong-lang or
    untagged drops via `(> (count :all-blocks) (count :blocks))`.
  - `:saw-fence?` — boolean; true when the raw response contained at
    least one fence-shaped line. Lets callers distinguish the
    fenceless-fallback path (`:saw-fence? false` plus one `:lang
    nil` block) from a clean fenced response.
  - `:malformed?` — boolean; true when the fence parser flagged a
    torn boundary (glued close+open or unclosed terminal fence). Use
    this to attach a more specific recovery hint than "parse failed".
- `codes/extract-code-blocks-detail` — new internal helper that
  returns the full parser observation `{:blocks :saw-fence?
  :malformed?}`. The public `codes/extract-code-blocks` keeps its
  bare-vec contract by delegating.

### Changed
- `code-tail-pointer-text` shrunk from a 4-bullet `Rules:` block to a
  single-line directive: `"Reply with \`\`\`lang … \`\`\` fenced blocks;
  untagged or other-lang fences are DROPPED."`. The retired bullets
  (opener/closer on own line, blank line between blocks, no prose,
  no glued boundaries) were either over-prescription or already
  handled by the FenceNormalizer. Saves ~40 tokens per `ask-code!`
  call without weakening the strict-lang contract; the warning that
  untagged or wrong-lang fences are silently dropped stays explicit.

## [v0.5.4] - 2026-05-19

### Changed
- chore: release v0.5.4
- feat(router): bump :fallback-after-ms default 30s -> 60s; drop 2 flaky live tests
- feat(router): hard-cap fallback-after-ms + on-chunk passthrough + spec-aligned :routed/trace
- feat: harden SSE stream parsing
- svar: TTFT 10s->30s, idle 10s->45s
- svar: drop virtual threads; TTFT/idle default to 10s
- feat(llm): TTFT watchdog + unified streaming-timeout opts across public API
- fix(llm): raise DEFAULT_IDLE_TIMEOUT_MS 60s -> 120s
- feat(llm): idle-stream watchdog for streaming HTTP responses
- release: update version files for v0.5.3, bump to next dev version


## [v0.5.4] - 2026-05-19

### Changed
- `DEFAULT_RATE_LIMIT_ROUTING :fallback-after-ms` default bumped from
  30 000 ms to **60 000 ms**. Anthropic, OpenAI, and z.ai routinely emit
  `Retry-After` headers in the 30-60 s range under quota pressure on
  reasoning-heavy workloads; a 30 s budget clamped these to ~30 s and
  forced cross-provider fallback when the same provider was about to
  clear. 60 s lets the same-provider retry schedule complete in most
  real-world quota windows while still bounding the wait so a single
  user request cannot hang for minutes. Callers that need the prior
  behavior set `{:router {:rate-limit {:fallback-after-ms 30000}}}`
  explicitly.

### Added
- `:router :rate-limit` policy (`:same-provider-delays-ms`,
  `:fallback-after-ms`, `:respect-retry-after?`, `:fallback-provider?`)
  is now a hard cap on the same-provider 429 phase, not a wait floor.
  Each configured delay clamps to remaining budget so the loop never
  overshoots; once the schedule is exhausted OR `elapsed ≥ budget`,
  the router falls back immediately. The previous "pad to boundary"
  reading would have stalled requests deliberately past the budget
  and is gone.
- `:llm.routing/provider-retry` events now carry `:elapsed-ms` and
  `:error` alongside `:attempt` / `:delay-ms`; `:llm.routing/provider-fallback`
  events carry `:elapsed-ms` measured from the first 429 of the
  same-provider phase. Persistence + TUI consumers can render the
  wait reason without re-deriving from `:at-ms` diffs.
- `:on-chunk` is threaded from caller opts into `resolve-routing` prefs
  so routing events fire live alongside streaming content for every
  routed entrypoint (`ask!`, `ask-code!`, `abstract!`, `eval!`,
  `refine!`, `sample!`, `routed-chat-completion`). Previously they
  landed only in the final `:routed/trace` and the TUI saw nothing
  during multi-second 429 retry sleeps.

### Removed
- `core-test/abstract!-integration-test` (entire `defdescribe`, 8 cases
  across 4 `describe` blocks) and `router-zai-live-test/":deep +
  preserved succeeds — clear_thinking:false accepted"` removed. Every
  case asserted on the exact content shape returned by live LLM calls
  via the Blockether LiteLLM proxy (gpt-4o) or z.ai (glm-4.7); under
  load the proxy intermittently truncates JSON, returns HTTP 500 from
  a downstream Copilot auth hiccup, or emits empty content. Each
  flake reproduced in CI was an upstream infra problem, never an svar
  regression. `abstract!-baseline-test` and `router-zai-live-test`'s
  `:quick + preserved` variant cover the same code paths without the
  flake; once we have a deterministic recording fixture for Blockether
  One we can put the integration coverage back behind it.

### Added
- Time-to-first-token watchdog as a sibling of the idle-stream watchdog.
  New `:ttft-timeout-ms` option on `chat-completion` / `ask!` / `ask-code!`
  / `abstract!` / `eval!` / `refine!` / `sample!` / `routed-chat-completion`
  bounds the pre-headers phase (before `http/post` returns and the body
  `InputStream` becomes available). On fire it interrupts the calling
  thread inside `HttpClient.send -> CompletableFuture.get` and surfaces
  typed `:svar.core/stream-ttft-timeout`. Default 90 s
  (`router/DEFAULT_TTFT_TIMEOUT_MS`), matching Anthropic SDK PR #959.

  Two distinct phases, two distinct watchdogs:
  - TTFT covers "upstream accepts TCP+TLS, never sends response headers"
    — the iter-7 reproduction class. Idle watchdog cannot reach this
    phase because it needs the body stream to operate on.
  - Idle covers "headers received, then stream wedges mid-flight".

  Both keys flow through the same precedence chain (caller `opts` >
  router `:network` > package default) thanks to the new `LLM_PASSTHROUGH_KEYS`
  membership; passing an explicit `nil` per call disables each
  independently. `routed-chat-completion` now reads router defaults via
  the same helper, so direct callers get unified handling without
  re-implementing the precedence chain.

### Changed
- Watchdog tick-resolution capped at 5 s. Previously
  `start-idle-stream-watchdog!` used `(quot idle-timeout-ms 4)` as the
  per-tick sleep, which meant a 120 s default idle timeout parked the
  daemon thread for 30 s between checks — callers waiting on shutdown
  could sit for up to 30 s after the read loop ended. Clamped to
  `[100, 5000]` ms so caller-side shutdown latency is at most 5 s while
  the firing precision still tracks the configured deadline closely.
  `start-ttft-watchdog!` converted from a single `Thread/sleep
  ttft-timeout-ms` to a poll loop with the same clamp, eliminating a
  long-lived thread parked past caller completion.

- Idle-stream watchdog for streaming HTTP responses. New
  `:idle-timeout-ms` option on `chat-completion` / `ask!` / `ask-code!`
  closes the SSE `InputStream` if no bytes arrive within the window and
  surfaces a typed `:svar.core/stream-idle-timeout` ex-info. Default is
  `router/DEFAULT_IDLE_TIMEOUT_MS` (120s / 2 min, matching Anthropic's
  own SDK proposal `anthropics/anthropic-sdk-typescript#867` for the
  per-request override). Pass `:idle-timeout-ms nil` to disable; bump
  to 240-300 s for Opus extended-thinking workloads (anthropics/claude-
  agent-sdk-typescript#44 documents ~185 s legitimate silences). Distinct
  from the existing `:timeout-ms` (whole-request cap): the idle watchdog
  tolerates arbitrarily long total durations as long as the stream keeps
  emitting bytes (content deltas, SSE `: ping` keepalives, or blank
  separators — every `.readLine` resets the timer, so the watchdog is
  ping-aware for free). Motivation: on JDK 25 + HTTP/2 streaming bodies
  `HttpRequest.Builder.timeout` doesn't reliably fire when the upstream
  sends headers and then stalls without body frames (real repro: 11-minute
  hang on z.ai glm-5.1 past the 5-min request timeout, never raised).
  The watchdog is signal-driven so stalls surface in seconds regardless
  of the JDK timer's mood.
- `::stream-started` and `::stream-headers` trove logs around the
  streaming HTTP boundary, paired with the existing `::stream-finalized`.
  Closes the observability gap that made mid-call stalls invisible
  (previously only `:stop`-shaped events were emitted).

## [v0.5.3] - 2026-05-13

### Changed
- release v0.5.3 \u2014 strict :lang on ask-code!, blocks-only return, Markdown-code-blocks prompt
- strict :lang on ask-code! + drop :result + Markdown-code-blocks prompt
- release: update version files for v0.5.2, bump to next dev version


## [v0.5.3] - 2026-05-13

### Changed (BREAKING)
- `ask-code!` `:lang` is now REQUIRED. The previous `"clojure"` default is
  gone; callers must pass an explicit non-blank string. Throws
  `:svar.core/invalid-lang` otherwise.
- `select-blocks` now drops `:lang nil` (untagged) blocks unconditionally
  instead of treating them as a wildcard match. Models MUST tag their
  Markdown code block with the requested lang. The lenient+ fenceless-
  fallback path in `extract-code-blocks` still produces a `:lang nil`
  block, but it no longer survives `select-blocks`.
- `ask-code!` return map no longer contains `:result` (the concatenated
  source string). `:blocks` is the single source of truth; callers that
  want a concatenated string call `codes/concat-sources` themselves. The
  streaming `on-chunk` payload also drops `:result`.
- `code-tail-pointer-text` rewritten as a compact 5-line Rules: list.
  Now spells out the strict-lang contract ("Untagged or other-lang blocks
  are DROPPED") so models learn the rule in-context instead of being
  punished invisibly. Says "Markdown code blocks" instead of "fences"
  for precision. ~280 chars vs the previous ~480.

## [v0.5.2] - 2026-05-12

### Changed
- fix: let llm-headers override Copilot initiator
- release: update version files for v0.5.1, bump to next dev version

## [v0.5.1] - 2026-05-12

### Changed
- fix: recover trailing unclosed fenced streams
- release: update version files for v0.5.0, bump to next dev version


## [v0.5.0] - 2026-05-11

### Changed
- release: v0.5.0 — Java fence parsers, kill O(N²) per-chunk re-parse
- perf: kill O(N²) per-chunk re-parse + Java fence parsers
- release: update version files for v0.4.15, bump to next dev version


## [v0.5.0] - 2026-05-11

### Fixed
- **Streaming responses no longer hang on long completions.** `ask-code!*`
  used to invoke `codes/extract-code-blocks` on every SSE delta over the
  *full* accumulated buffer. Combined with `(?m)…$` regex normalizers,
  total work was quadratic in stream size. Live repro on glm-5.1 wedged a
  Vis TUI virtual thread in `java.util.regex.Pattern$BmpCharPropertyGreedy.match`
  for minutes (Vis conversation `0c8188ac`). Streaming `on-chunk` now
  signals progress only (`:raw`, `:reasoning`, `:done?`); the final
  parse happens exactly once after the stream closes and is surfaced in
  the `:done? true` chunk and the return value. Mid-stream `:result` /
  `:blocks` are `nil` — a deliberate contract change.

### Added
- **`com.blockether.svar.FenceNormalizer` (Java).** Single linear scan
  over the input. Three fence transforms (opener-split,
  inline-boundary-split, closer-split) folded into one fused per-line
  emit. Fast paths for inputs without carriage returns and without
  backticks. Replaces the prior `(?m)…` regex pipeline in
  `codes/normalize-*`.
- **`com.blockether.svar.FenceBlocksParser` (Java).** Line-based fence
  block parser. Body materialised with one `String.substring` per block
  (bodies are contiguous slices of the normalized input). Replaces the
  Clojure `parse-fenced-blocks` loop.
- **Bench suite under `bench/`** with `:bench` alias (`criterium`
  `0.4.6`). Reproduces the Vis hang scenario and tracks throughput of
  the new Java parsers.

### Performance
- `extract-code-blocks` end-to-end on a 0.87 MB / 12 000-line fenced
  response: **2.80 ms** (~310 MB/s). Pre-fix: minutes of CPU.
- `FenceNormalizer/normalize`: 1.02 ms on the same input.
- `FenceBlocksParser/parse`: 1.54 ms on the same input.
- `pathological-line` (78 KB single line with stray backticks +
  glued closer): 166 µs.

### Changed
- `codes/normalize-fence-openers`, `normalize-fence-closers`,
  `normalize-inline-fence-boundaries`, `parse-fenced-blocks`,
  `malformed-fence-fragment?` and the `FENCE_LINE_RE` constant are
  gone. Their behaviour now lives in the Java parsers behind the
  existing public `codes/extract-code-blocks` API.

## [v0.4.15] - 2026-05-10

### Changed
- release: v0.4.15 — models.dev catalog integration
- release: update version files for v0.4.14, bump to next dev version


## [v0.4.15] - 2026-05-10

### Added
- **models.dev catalog integration.** Bundled snapshot at
  `resources/models.dev.json` (1.9 MB, 118 providers) drives pricing,
  context, modalities, cache-read/write, family, capability flags,
  knowledge cutoff, and release dates for every known provider model.
  Refresh with `make refresh-models`.
- New ns `com.blockether.svar.internal.modelsdev` exposing `catalog`,
  `provider-models`, `provider-meta`, `normalize-model`, `resolve-models`,
  and `merge-overlay`.
- `:pricing-source` overlay key on `KNOWN_PROVIDERS` redirects catalog
  lookup to a different provider id. `:openai-codex` and
  `:anthropic-coding-plan` now meter at **retail** OpenAI / Anthropic
  rates (honest accounting once plan quota is exceeded).
- `:modalities`, `:cache-read`, `:cache-write`, `:input-limit`,
  `:output-limit`, `:family`, `:knowledge-cutoff`, `:release-date`,
  `:tool-call?`, `:attachment?`, `:open-weights?`, `:temperature?`
  surface on every `provider-model-entry` / `(:models provider)`.

### Changed
- `KNOWN_PROVIDER_MODELS` slimmed to wire/policy-only overlays.
  Pricing/context flow from the catalog by default; overlays add only
  what the catalog can't express (Anthropic 5m/1h cache tiers,
  OpenAI long-context tiers, GLM `:json-object-mode?`, Copilot
  per-model `:extra-body` + `:reasoning-style`).
- `provider-model-entry` returns catalog ⊕ overlay merge (overlay wins
  on wire keys, pricing maps deep-merge so overlay rate overrides keep
  catalog `:cache-read` / `:cache-write`).
- `MODEL_CONTEXT_LIMITS` and `MODEL_PRICING` now union catalog + overlay
  via the new private `merged-provider-models`, so legacy
  `tokens/estimate-cost` and `context-limit` see the full catalog.
- `:zai-coding` no longer duplicates `:zai`'s GLM table; inherits via
  new `:provider-model-source :zai` (overlay) +
  `:pricing-source :zai` (retail metering for subscription overage).
- `resources/` is now on `:paths` in `deps.edn` and copied into the jar
  by `build.clj` so the bundled catalog ships with every release.

### Removed
- Built-in `:blockether` provider (`KNOWN_PROVIDERS` entry, model table,
  `BLOCKETHER_LLM_DEFAULT_MODEL` env fallback, README built-in mention).
  Still fully usable as a user-supplied custom provider — callers pass
  `:base-url` and per-model `:pricing` / `:reasoning?` like any other
  custom provider.

## [v0.4.14] - 2026-05-09

### Changed
- anthropic: demote interior thinking blocks on wire to dodge replay 400
- preserve upstream HTTP body on :svar.core/http-error ex-data


## [v0.4.13] - 2026-05-09

### Changed
- feat: platform-agnostic OAuth-aware models! + Codex /codex/models
- release: update version files for v0.4.12, bump to next dev version


## [v0.4.13] - 2026-05-09

### Added
- `models!` is now OAuth-aware and platform-agnostic. The internal `http-get!`
  routes through the same `make-llm-headers` dispatcher chat does, so
  Anthropic OAuth tokens (Claude Code subscription) attach
  `anthropic-version`, `anthropic-beta`, `user-agent`, `x-app`; Anthropic
  API keys attach `x-api-key`; everything else falls back to bearer auth.
  Provider `:llm-headers` (e.g. Codex `chatgpt-account-id`) merge on top.
- Per-provider `:models-path` + `:models-query-params` hooks in
  `KNOWN_PROVIDERS`. `:openai-codex` now points at
  `/codex/models?client_version=1.0.0` to surface the live Codex
  inference fleet (gpt-5.5, gpt-5.4, gpt-5.3-codex, ...). The bare
  `/models` route on the same host returns chatgpt.com product
  metadata, not inference models.
- `normalize-models-response` accepts both OpenAI/Anthropic
  `{:data [...]}` and ChatGPT-backend `{:models [{:slug ...}]}`
  shapes; `:slug` promotes to `:id` so downstream filters work
  unchanged.
- `models!` returns `[]` on HTTP failure by default; pass
  `{:strict? true}` to surface the underlying `ex-info`.

### Fixed
- Anthropic Claude subscription `/v1/models` no longer 400s on
  "anthropic-version: header is required" — the OAuth header set
  flows through the same code path used for `/v1/messages`.

## [v0.4.12] - 2026-05-08

### Changed
- feat: extension + llm improvements
- release: update version files for v0.4.11, bump to next dev version


## [v0.4.11] - 2026-05-08

### Changed
- fix: align Anthropic OAuth and adaptive thinking
- release: update version files for v0.4.10, bump to next dev version


## [v0.4.10] - 2026-05-07

### Changed
- Add Anthropic subscription provider support
- release: update version files for v0.4.9, bump to next dev version


## [v0.4.9] - 2026-05-07

### Changed
- Reuse OpenAI reasoning for Copilot
- release: update version files for v0.4.8, bump to next dev version


## [v0.4.8] - 2026-05-07

### Changed
- Fix Copilot reasoning wire format
- release: update version files for v0.4.7, bump to next dev version


## [v0.4.7] - 2026-05-07

### Changed
- Fix Copilot GPT prompt budgets
- release: update version files for v0.4.6, bump to next dev version


## [v0.4.6] - 2026-05-07

### Changed
- Fix Codex GPT context windows
- release: update version files for v0.4.5, bump to next dev version


## [v0.4.5] - 2026-05-07

### Changed
- Fix model context limits and add GLM-5V Turbo
- release: update version files for v0.4.4, bump to next dev version


## [v0.4.4] - 2026-05-04

### Changed
- fix(github-copilot): normalize Claude routing metadata
- release: update version files for v0.4.3, bump to next dev version


## [v0.4.3] - 2026-05-04

### Changed
- Preserve reasoning summary boundaries
- Harden code fence extraction and pricing metadata
- Keep encrypted Responses reasoning out of visible reasoning
- Force streaming for Copilot business endpoints
- Support Copilot routing and Responses reasoning state
- release: update version files for v0.4.2, bump to next dev version


## [v0.4.2] - 2026-05-03

### Changed
- Surface cached token usage
- Max retries for the COD
- Preserve whitespace-only stream deltas
- Reject truncated SSE streams
- Harden ask-code streaming chunks
- Harden ask-code fence extraction
- fix(codex): stream responses endpoint
- Rename OpenAI api-style keys and document transports
- Document ask-code and verbosity controls
- Add transparent OpenAI Responses routing and verbosity control
- Add generic reasoning fallbacks for output-style responses
- release: update version files for v0.4.1, bump to next dev version


## [v0.4.1] - 2026-04-29

### Changed
- ask-code!: plain-text completion + fenced code-block extraction
- Add schema-tail-pointer
- release: update version files for v0.4.0, bump to next dev version


### Added
- `ask-code!` / `ask-code!*`: plain-text completion + fenced code-block
  extraction. Sibling of `ask!` for callers that want raw source (e.g.
  Clojure for an RLM agent loop) instead of a structured JSON envelope.
  No spec, no schema-prompt inlining, no JSON-mode tricks. Sends
  `:messages` verbatim, parses the assistant response, filters by
  `:lang` (default `"clojure"`), and returns the concatenated source.
  Returns `{:result :blocks :raw :reasoning :tokens :cost :duration-ms}`;
  empty `:result` (no matching blocks) is a valid success — the caller
  decides what to do with it. Throws on transport-level failures only
  (`:svar.llm/empty-content`, HTTP errors).
- `ask-code!` / `ask-code!*`: `:code-tail-pointer?` option (default
  `true`). Mirrors the `ask!*` schema-tail-pointer feature for the
  fenced-code path: appends a short, lang-aware reminder as the LAST
  text block of the LAST user message ("Reply with `lang` source inside
  ```lang … ``` fences. …"). Restores recency-driven format adherence on
  long transcripts without burning a cache breakpoint. Set to `false` to
  opt out (e.g. quirky local models that double-emit on reminders).
- `extract-code-blocks` (re-exported on `svar.core`): pure utility that
  parses fenced code blocks from a raw text string. Returns a vector of
  `{:lang <str-or-nil> :source <str>}`. Lenient+: matches
  ` ```clojure ` / ` ``` ` (untagged) / falls back to treating the entire
  input as one untagged block when no fence is present. Multi-block aware.

## [v0.4.0] - 2026-04-28

### Changed
- release: v0.4.0 — provider-noise hardening (format-retries, json-mode, envelope)
- release: update version files for v0.3.11, bump to next dev version


## [v0.4.0] - 2026-04-28

### Added
- `ask!` / `ask!*`: `:format-retries` option (default `0`). When the
  provider returns content that fails schema parsing
  (`:svar.spec/schema-rejected`, `:svar.spec/required-field-missing`),
  svar can re-prompt the model with a tiny FORMAT-RETRY turn and try
  again locally instead of bubbling the failure to the caller. Each
  attempt is recorded in the result map under `:format-attempts` (only
  surfaced when retries actually happen) and in the terminal exception's
  ex-data. Lets agent loops absorb provider-format noise without burning
  user-visible iteration budget. Configurable via `:format-retry-on`
  (default set: `#{:svar.spec/schema-rejected :svar.spec/required-field-missing}`;
  callers can opt in to retrying `:svar.llm/empty-content` too).
- `ask!` / `ask!*`: `:json-object-mode?` option. When true on `:openai`
  api-style providers, auto-injects `response_format: {type: "json_object"}`
  into the request body. Hardens models that historically leak prose into
  `content` under `:deep` reasoning. Defaults to model metadata: GLM family
  (`glm-5.1`, `glm-4.7`, `glm-5-turbo`, `glm-4.6`, `glm-4.6v`) is opted in
  by default across `:zai`, `:zai-coding`, and `:blockether` providers.
  Caller's explicit `:extra-body :response_format` always wins.
- `ask!`: `:on-format-error` routing strategy. `:fail` (default) preserves
  current behavior; `:fallback-provider` treats schema/format-typed errors
  as transient and tries the next provider/model in the fleet, excluding
  the offender. The terminal exception (when all providers fail) carries
  the LAST format error's full envelope plus `:routed/trace` and
  `:format-failed`.
- Schema-rejection and `:svar.llm/empty-content` exceptions now carry the
  full forensic envelope (`:model`, `:api-style`, `:chat-url`,
  `:duration-ms`, `:api-usage`, `:reasoning`, `:content`, `:http-response`,
  `:format-attempts`) verbatim in ex-data — no truncation. Lets callers
  reproduce / persist / display the failing call without scraping logs.

### Changed
- Schema enforcement banner (`SCHEMA_ENFORCEMENT_BANNER` rendered into
  every spec prompt) now explicitly states the top-level value must be a
  JSON object (not a JSON string) and the first non-whitespace character
  must be `{`. Reduces the GLM prose-leak rate without auto-injection.
- All svar primitives that wrap `ask!*` internally (`abstract!`,
  `abstract!*`, `eval!`, `eval!*`, `refine!`, `refine!*`, `sample!`)
  now propagate the new options (`:format-retries`, `:format-retry-on`,
  `:json-object-mode?`, `:on-format-error`, `:cache-system?`,
  `:extra-body`, `:timeout-ms`, `:check-context?`, `:output-reserve`)
  through every internal LLM call. Previously these were silently
  dropped at the `select-keys` boundary inside helpers — e.g.
  `(svar/abstract! router {:format-retries 2 ...})` would have ignored
  the retry budget on every CoD iteration. Centralised through a new
  private `LLM_PASSTHROUGH_KEYS` constant + `llm-passthrough` helper so
  future svar-level options stay consistent across the public surface.


## [v0.3.11] - 2026-04-27

### Changed
- llm: prompt caching, multi-block content, spec-prompt placement
- verify: add GraalVM safety ratchet, fix existing reflection / boxed-math hits

### Fixed
- spec: count ref usages across the whole spec graph (main spec + every
  spec in the registry) instead of just the main spec's fields.
  Transitively-referenced refs (e.g. `Group.items: item[]` when only
  `:group` is in the main spec's `:refs`) used to be partitioned as
  "unused" and dropped from the rendered prompt; the LLM saw
  `items: item[]` with no `item { … }` definition and degraded into
  positional arrays. Adds a regression test under
  `spec->prompt-test → transitive ref usage`.

## [v0.3.10] - 2026-04-26

### Changed
- fix: remove <objective> wrapping from system messages
- release: update version files for v0.3.9, bump to next dev version

## [v0.3.9] - 2026-04-25

### Changed
- fix: update streaming tests for reasoning-first chunks
- fix: stream reasoning chunks before content arrives
- release: update version files for v0.3.8, bump to next dev version


## [v0.3.8] - 2026-04-22

### Changed
- chore(release): rename SVAR_VERSION to VERSION and bump to 0.3.8
- refactor(router): replace resolve-root-model with resolve-effective-model
- release: update version files for v0.3.6, bump to next dev version


## [v0.3.6] - 2026-04-20

### Changed
- fix: remove per-field strict rejection, fix schema messages, auto-wrap bare vectors
- release: update version files for v0.3.5, bump to next dev version


## [v0.3.5] - 2026-04-20

### Changed
- feat: full EDN/Clojure fence support + deeply nested keyword parsing
- release: update version files for v0.3.4, bump to next dev version


## [v0.3.4] - 2026-04-20

### Changed
- feat: expose raw HTTP response in :svar.llm/empty-content ex-data
- release: update version files for v0.3.3, bump to next dev version


## [v0.3.3] - 2026-04-20

### Changed
- fix: surface empty-content from providers as :svar.llm/empty-content
- release: update version files for v0.3.2, bump to next dev version


## [v0.3.2] - 2026-04-19

### Changed
- feat: ::values vector shorthand for values-only enums
- release: update version files for v0.3.1, bump to next dev version


## [v0.3.2] - 2026-04-19

### Added
- **`::values` vector shorthand** — enum fields can now declare values as a
  plain vector `[\"high\" \"medium\" \"low\"]` instead of a `{value desc}`
  map. `spec->prompt` emits the inline `\"a\" or \"b\"` type union but
  skips the per-value comment block — meaningful savings on system
  prompts that declare self-explanatory enums (`confidence`, `model
  class`, `answer-type`, etc.). The validator treats both shapes
  identically. Back-compatible: existing `{value desc}` maps keep
  emitting per-value docs unchanged.

## [v0.3.1] - 2026-04-19

### Changed
- test: expand live :zai-coding reasoning coverage (quick/balanced/deep + preserved)
- feat: abstract reasoning-depth API + per-style translation
- release: update version files for v0.3.0, bump to next dev version

## [v0.3.0] - 2026-04-17

### Changed
- fix: improve SSE streaming error diagnostics
- refactor: let callers control reasoning params
- fix: allow reserved chars in spec descriptions
- fix: stop auto-wrapping bare arrays for single :many specs
- chore: drop allure reporting and test fixture cruft
- release: update version files for v0.2.0, bump to next dev version


## [v0.2.0] - 2026-04-14

### Changed
- feat: add reasoning-params to glm-5.1 and glm-5-turbo — default medium, RLM overrides dynamically
- feat: add *log-context* for log correlation — callers can bind {:query-id :iteration} to prefix all HTTP logs
- fix: demote SAP warnings to :debug — ExtractedFromMarkdown noise
- feat: compact logs for SAP warnings, HTTP retries, errors — single-line with symbols
- feat: compact single-line LLM logs — → HTTP model=X tokens=N and ← HTTP model=X 150ms in=N out=N
- feat: add Streaming section to README, consolidate parsing sections, fix streaming on-chunk paren issue + nil-result suppression, pass tokens/cost in streaming chunks
- feat: add Router section to README, consolidate Functionalities table, rename cb-* opts to failure-threshold/recovery-ms, remove RECOMMENDATIONS.md
- chore: strip RLM from RECOMMENDATIONS.md, lower verify.sh test floor to 350
- chore: remove target, .omc, PLAN.md — RLM cleanup
- refactor!: excise RLM, PageIndex, git ingestion, bench, paren-repair — moved to ../vis
- wip(rlm): production cutover to SQLite — Datalevin gone from src/
- feat(rlm): SQLite store foundation — DDL, FTS5, entity/conv/query/iter ops
- refactor(rlm): kill :db-info-atom — 37 sites, ZERO mutations, pure ceremony
- refactor(rlm): encapsulate env atom access behind rlm-env/* accessor fns
- refactor(rlm): eliminate sub → core cyclic dep via parameter injection
- fix: HTTP client shutdown hook + kill requiring-resolve hacks in sub.clj
- fix(router): refresh pricing data (2026-04-12 audit)
- refactor(rlm): Phase 4 — extract rlm/env.clj + atom grouping (12 → 7)
- feat(rlm): Phase 7 + 8 + named conversations + PLAN update
- refactor(rlm): Phase 5 — extract query.clj + configurable .svar dir + user recs
- fix(rlm): Phase 6 — atomic CAS in with-depth-tracking (race condition)
- refactor(rlm): Phase 3 — extract QA pipeline to rlm/qa.clj + rlm/qa_manifest.clj
- refactor(rlm): Phase 0-2 — core.clj compaction, trace + PageIndex extraction, QA rename
- feat(rlm): skill change detection, reference files, body auto-patch
- feat(rlm): async skill auto-refine + depth guard on skill loading
- feat(rlm): skills-as-documents + skill-manage SCI tool
- feat(rlm): parallel batch + public hooks/tools API
- feat(rlm): skills system, sub-rlm-query, concurrency primitives
- refactor(rlm): hook system v3 — eliminate dynamic vars, namespaced status/error ids, extract rlm/data.clj
- Continuation
- feat(rlm): cancel-query! + :on-iteration callback for query control
- refactor(rlm): persist git :repo attachments in Datalevin, drop env atoms
- feat(rlm): wire git runtime via JGit, multi-repo aware, git- prefixed SCI tools
- feat(rlm): adaptive eval-timeout, rel-query SCI tools, enum guard
- feat(rlm): persist vars as child entities, thread llm-opts through CoVe, fix duration tracking
- fix(rlm): fix re-find bug, nil-guard make-chat-url, stabilize integration tests
- fix(rlm): restore-var binds in SCI sandbox, cleanup dead params and nil consistency
- feat(rlm): add conversation restore tools
- chore: update test fixture manifest
- fix(test): update caveman assertion to match current prompt
- fix(test): guard streaming tests behind integration-tests-enabled?
- feat(rlm): add git commit ingestion pipeline
- Add mandatory clj-paren-repair for Clojure delimiter errors
- chore: ultra-caveman CLAUDE.md communication style rules
- refactor(rlm): split caveman output — iterations terse, final answer normal English
- chore: update test fixture manifest
- refactor(rlm): update tests, docs, and bench for explicit :db spec
- refactor(rlm): wire explicit :db spec through create-env and create-rlm-env
- refactor(rlm): add explicit db-spec API to create-rlm-conn
- chore: remove CRITICISM.md
- Engage Caveman!
- fix(rlm): gate SCI execution and validation on Clojure language only
- fix(rlm): skip edamame validation for non-Clojure final answers
- chore: checkpoint rlm hardening and workspace updates
- perf(rlm): cache QA corpus snapshot for manifest fingerprinting
- fix(rlm): harden QA manifest resume fingerprinting and persistence
- feat(router): add minimax-m2.7, gemma4:31b, qwen3.5:397b to blockether
- refactor(rlm): simplify get-locals to sci/eval-form + reduce-kv
- feat(rlm): RL Q-values, co-occurrence edges, certainty normalization, QA resume, SCI isolation
- fix(bench): restore test form in failure reports, safe string embedding
- fix(bench): fix 7 unbalanced test forms in 4clojure dataset, bb script debug
- refactor(rlm): split parse-clojure-syntax into composable check functions
- fix(rlm): bare list detection in parse-clojure-syntax, bb timeout 60s, PROBLEMS.md
- fix(vitality): lazy certainty decay as pure computation, no DB writes per query
- fix(vitality): wire Bayesian certainty into page vitality scoring
- feat(vitality): Bayesian certainty per document (Beta distribution)
- fix(vitality): merge spreading activation with find-related, fix canonical sibling traversal
- test: memory system tests (batch search, BFS, canonical-id, spreading activation)
- feat(vitality): spreading activation across connected pages
- fix: PageIndex ID collision, QA batch retry, actionable error messages
- feat: auto-translate non-English content to English at ingest + query
- fix(test): sanitize_code_test quality improvements
- fix(test): remove redundant 'user namespace from sanitize_code_test
- fix(test): sanitize_code_test SCI namespace isolation
- fix(bench): reset circuit breaker between tasks to prevent cascading failures
- feat: search-documents-batch! + results->markdown renderer
- refactor: migrate all query-env! callers to messages vector
- feat(entity): multimodal query-env!, canonical-id linking, BFS graph traversal
- feat(entity): unified entity model with closed type enums
- feat(bench): add median/p90/p99/std-dev stats and --compare command
- docs(rlm): add deref-with-timeout hint to system prompt
- feat(rlm): add SCI futures addon (future, pmap, promise, delay, deliver)
- feat(rlm): rename SCI default ns from 'user to 'sandbox
- feat(rlm): proper SCI stdout capture, functions in var index, docstring hint
- feat(rlm): edamame syntax validation for code blocks and final answers
- fix(bench): revert to inline substitution, trim RLM prompt, REPL hint
- feat(bench): separate PI prompt, update qwen context to 128K
- feat(bench): PI local support via router, improved strip-code-fence, qwen 9b model
- feat(vitality): ACT-R memory decay with type-aware metabolic rates
- feat(rlm): API-style dispatch, LM Studio provider, sandbox fixes, bench hardening
- feat: OCR extraction strategy, Anthropic API support, HTTP/1.1 fix, LM Studio provider
- fix(rlm): allow resolve/ns-resolve in SCI (read-only, needed for doc injection)
- fix(rlm): remove Object/Thread/Class from SCI imports, proper :deny list
- fix(rlm): restore clojure.java.process require (linter stripped it)
- feat(rlm): add BigInteger + BigDecimal to SCI classes and imports
- feat(rlm): execute code blocks BEFORE accepting final (self-test gate)
- fix(rlm): auto-repair final answer parens before storing
- feat(rlm): "NEVER guess, ALWAYS test" rule in system prompt
- feat(rlm): reject untested finals + mandatory self-test in 4clojure
- fix(rlm): validate-final uses keyword case, not name conversion
- fix(llm,vision): cap vision max_tokens at 15K, merge caller extra-body
- fix(rlm): validate-final handles keyword and string answer-type/language
- feat(rlm): lazytest in SCI + fix validate-final enum handling
- fix(rlm): generic NPE hint instead of misleading method-on-nil assumption
- feat(rlm): specialized error hints with context extraction
- feat(rlm): conditional error hints in feedback, not system prompt
- fix(rlm): trim system prompt 1748 -> 667 tokens
- feat(bench): 4clojure self-test workflow + query-opts passthrough
- fix(rlm): reject final answers with bare % args outside #()
- fix(rlm): remove all SCI :deny restrictions
- fix(rlm): allow require/import/ns in SCI, add vector/LazySeq/nil hints
- refactor(rlm): remove str-* and set-* helpers, use namespace aliases
- refactor(rlm): remove 119 redundant SAFE_BINDINGS, SCI has them built-in
- feat(rlm): add abs, parse-long, parse-double, parse-boolean, parse-uuid, infinite?, NaN? to SCI
- fix(bench): increase task timeout 5min -> 10min, fix misleading label
- feat(rlm): transducer hint in COMMON ERRORS system prompt
- fix(rlm): reject final answers containing __ placeholder
- feat(rlm): validators for all FINAL_SPEC languages
- feat(rlm): FINAL_SPEC answer-type + language fields for typed validation
- refactor(rlm): move final answer validation to spec-level validator
- feat(rlm): validate final answers that contain code before accepting
- refactor(rlm): use sci/copy-ns for standard namespaces in SCI
- docs: add SCI sandbox and benchmark sections to CLAUDE.md
- fix(rlm): drop real clojure.pprint from SCI - pure zprint backed
- feat(rlm): clojure.pprint/pprint backed by zprint, keep print-table/cl-format
- feat(rlm): real clojure.pprint in SCI + more error hints in system prompt
- feat(rlm): expose more zprint fns in SCI (czprint, set-options!, zprint-file-str)
- fix(rlm): manually bind zprint fns instead of ns->sci-map
- feat(rlm): add pprint and pp aliases for zprint.core in SCI
- feat(rlm): alias clojure.edn -> fast-edn, clojure.pprint -> zprint in SCI
- feat(rlm): swap pprint for zprint, clojure.edn for fast-edn in SCI
- feat(rlm): add clojure.edn + clojure.pprint to SCI namespaces
- fix(bench): denormalize trajectory EDN - inline conversation, strip db refs
- refactor(rlm): align SCI :imports with Clojure/Babashka defaults
- feat(rlm): system prompt - each code[] entry must be complete expression
- fix(rlm): coalesce fragment code blocks before execution
- refactor(rlm): use SCI :imports for bare class names instead of duplicate :classes
- fix(rlm): bare class aliases in SCI (Character, Math, String, etc.)
- fix(rlm): restore DEBUGGING section in system prompt
- feat(rlm): COMMON ERRORS section in system prompt with actionable fixes
- fix(deps): downgrade datalevin 0.10.7 -> 0.10.3
- feat(rlm): pre-exec lint for nested #() + system prompt hints
- fix(bench): 4clojure prompt hints - nested #(), quoted lists, inline expr
- feat(rlm): add (sh) shell tool via clojure.java.process
- fix(rlm): lower realize-value limit to 100 elements
- fix(rlm): shared HTTP client, virtual threads, PersistentQueue, bounded lazy-seq, JSON/walk namespaces
- test(pageindex): remove broken output-dir validation test
- feat(rlm): paren-repair module for auto-fixing LLM delimiter errors
- refactor(bench): reorganize bench layout - common, benches/ subdir, trajectory EDN persistence
- feat(rlm): parallel per-page indexing + --force flag
- refactor(rlm)!: split build-index :path into extract + finalize phases
- refactor(vision): split fidelity prompt — copy text, keep detecting visuals
- Fixes
- test(pageindex): update filter tests for vision-layer filtering invariant
- feat(bench): trajectory collection, runtime hints, provider+model routing fix
- feat(rlm): system prompt improvements - data literals, SCI-as-REPL, style rules
- refactor(rlm): consolidate document tools into search-documents + fetch-content
- chore: remove legacy and backward-compat code
- chore(gitignore): bench-logs, bench/trajectories, schema-therapy pageindex variants
- rename: P-add! → fetch-content
- refactor(rlm)!: token-efficient system prompt + discoverable tool docs
- refactor(trajectory): build and store system-prompt at create-env time
- fix(trajectory): store system-prompt once, skip if already set
- fix(trajectory): store system-prompt on conversation at iteration-loop time
- fix(trajectory): resolve Datalevin entity refs, JSONL export working
- refactor(trajectory)!: rewrite trajectory.clj for query-based hierarchy
- refactor(trajectory)!: hierarchical schema — conversation → query → iteration
- feat(trajectory): add :iteration/final field for terminal answer
- refactor(trajectory): separate code/results fields, remove status
- fix(trajectory): sanitize executions for EDN serialization
- refactor(trajectory)!: iteration snapshots instead of sequential messages
- fix(trajectory): store messages on error/empty paths, include next-optimize
- fix(trajectory): reconstruct-conversation uses stored ITERATION_SPEC content
- fix(rlm): store ITERATION_SPEC JSON as assistant message content
- feat(rlm): persist iteration messages + executions for trajectory fine-tuning
- refactor(logging): merge ask-routed + chat-completion into llm-request/llm-response
- feat(logging): comprehensive LLM call chain logging
- refactor(rlm): proper types — enum next-optimize, nested ref final
- refactor(rlm)!: remove carry mechanism, enforce docstrings
- feat(rlm): improve system prompt — llm-query for coding tasks, general workflow
- feat(rlm): expand SCI sandbox with common Java classes
- fix(verify): reduce false positives in secret scan regex
- feat(rlm): LLM-driven model selection via :next-optimize in iteration spec
- refactor!: migrate ALL LLM functions to :routing API
- refactor!: migrate all ask! callers to :routing opts
- fix!: remove legacy ask! API, fix reasoning detection, add routing validation
- refactor(router): move router-stats, reset-budget!, reset-provider! to router.clj
- refactor!: delete defaults.clj, merge everything into router.clj
- refactor(router): add env-keys to KNOWN_PROVIDERS, simplify bench runner
- feat(llm): add :routing opts to ask!, RLM uses auto params
- refactor(router): create router.clj — single source of truth for routing
- fix(rlm): derive max_tokens from model context window (25%)
- fix(llm): merge reasoning-params into ask! extra-body
- refactor(rlm)!: replace routed-chat-completion with ask! in iteration loop
- feat(bench)!: overhaul benchmark suite — 4clojure, HumanEval, Pi agent, multi-provider
- chore: suppress unused-var warnings, clean up formatting
- feat(bench): add coding suites and EDNL run aggregation
- fix: streaming robustness, sci/intern, budget accuracy, done signal
- feat!: router-first API, RLM cleanup, SSE streaming
- fix: show errors in progress line when non-zero
- fix: prefix unused errors binding in print-progress


### Added

**Hook system v3** — per-tool `:before`/`:after`/`:wrap` chains and a global lifecycle `:hooks` map, both wired through `register-env-fn!` and `query-env!`. Policy (deny / transform / recover) lives in per-tool chains; observation (logging / metrics / UI streaming) lives in global hooks. See `rlm.tools/normalize-hooks` / `execute-tool` / `wrap-tool-for-sci` for the full engine.

Per-tool chains (attached via `register-env-fn!` tool-def):
  - `:before` — each hook receives the invocation map, may return `{:args v}` (transform args), `{:skip v}` (short-circuit, :after still runs), `{:error e}` (short-circuit to error), or nil.
  - `:after` — receives the outcome map, may return `{:result v}`, `{:error e}`, `{:result v :error nil}` (recover from failure), or nil. Independent sequential chain, NOT paired setup/teardown.
  - `:wrap` — ring-style middleware, vector is vec-LAST = outermost (matches `(-> handler inner outer)` convention).
  - Idempotent layered registration: calling `register-env-fn!` twice on the same symbol merges hooks by `:id`, same id replaces in place, new ids append, old ids preserved.
  - Throws caught and logged; iteration loop continues.
  - `(:invoke inv-map)` — call another registered tool through its own per-tool chain, bypassing global observers. Depth-tracked via explicit `query-ctx` (`:depth`), cap `MAX_HOOK_DEPTH` = 8.

Global lifecycle hooks (`query-env!` `:hooks {:on-iteration ... :on-cancel ...}`) — all pure observers, return ignored, exceptions swallowed:
  - `:on-iteration` — fires after `store-iteration!` with `{:iteration :status :thinking :executions :final-result :error :duration-ms}`. Status ∈ `#{:error :empty :success :final}`. Replaces the top-level `:on-iteration` opt.
  - Hook payloads + error terminal returns now also include `:status-id` namespaced keywords (for example `:rlm.status/error`, `:rlm.status/cancelled`) alongside legacy `:status`.
  - `:on-cancel` — fires when the cancel-atom is observed true.
  - `:on-chunk` — migrated from top-level `:on-chunk` opt into `:hooks`.
  - `:on-tool-invoked` / `:on-tool-completed` — fire around the per-tool pipeline for tools registered via `register-env-fn!`.

`query-env!` opts:
  - `:hooks {...}` — canonical entry point for global lifecycle hooks.
  - `:cancel-atom (atom false)` — caller-owned atom. Flip from any thread to cancel the in-progress query; the iteration loop finishes the current cycle and returns `{:status :cancelled}`. If omitted, `query-env!` creates a fresh one locally.
  - `:eval-timeout-ms` — unchanged. Clamped `[1s, 30min]`.

Inspection / maintenance:
  - `rlm/list-tool-hooks env sym` → `{:before [{:id :position :fn-name}] :after [...] :wrap [...]}`
  - `rlm/list-registered-tools env` → `[{:sym :hook-counts {:before :after :wrap}}]`
  - `rlm/unregister-hook! env sym stage id` → true/false

Other additions (unchanged from prior unreleased shipping):
- `rlm.schema/*eval-timeout-ms*` dynamic var replacing the former hardcoded `EVAL_TIMEOUT_MS` constant.
- `rlm.schema/MIN_EVAL_TIMEOUT_MS` (1s) and `rlm.schema/MAX_EVAL_TIMEOUT_MS` (30min) — hard bounds to prevent runaway SCI futures.
- SCI sandbox: `search-entities`, `get-entity`, `list-relationships` bound from existing `rlm.db` fns.
- `pageindex.vision/extract-text-from-pdf`: `:extraction-strategy` enum validation (throws on non-`#{:vision :ocr}`).
- **Git runtime wiring (W2 + W2b multi-repo).** `rlm/ingest-git!` opens git repos via JGit (no shell-out), reads commits, stores them as `:event` + `:person` + `:file` entities with relationships, and attaches each open `Repository` to the env keyed by repo-name. **Multi-repo by default** — call `ingest-git!` multiple times with distinct `:repo-name` values and every attached repo remains queryable. `.gitignore` does not affect JGit, so repos living inside gitignored subdirectories (e.g. `external-repos/foo/.git`) work transparently. The SCI sandbox exposes seven git query tools — all prefixed `git-` — that remain invisible unless `ingest-git!` has been called:
  - DB-backed (cross-repo, scope via `:document-id`): **`git-search-commits`**, **`git-commit-history`**, **`git-commits-by-ticket`**
  - JGit-backed (auto-dispatch, no `:repo` opt needed): **`git-file-history`**, **`git-blame`**, **`git-commit-diff`**, **`git-commit-parents`**
  - Path-based tools auto-route by path: single-repo mode accepts relative or absolute paths; multi-repo mode requires an absolute path inside one attached repo's worktree (throws `:rlm/no-repo-for-path` with `:reason :relative-path` otherwise).
  - SHA-based tools auto-route via real object-database presence check (not just SHA syntax validity). Ref names like `HEAD` are ambiguous in multi-repo mode and throw `:rlm/ambiguous-ref`.
  - System prompt renders one `GIT REPO` context block per attached repo (name, path, head short-sha, branch, commits-ingested). In multi-repo mode the tool-doc list advertises "pass ABSOLUTE path" guidance.
  - `dispose-env!` closes every attached `Repository` and clears both atoms.
  - New dep: `org.eclipse.jgit/org.eclipse.jgit 6.10.0`.
- `rlm.schema` commit attrs: `:commit/parents` (many strings, for graph walking) and `:commit/author-email` (denormalized for `db-search-commits` queries by author).
- `rlm.db/db-search-commits` — query commit entities by `:category`, `:since`, `:until`, `:ticket`, `:path`, `:author-email`, `:document-id`, `:limit`. Backs the `search-commits` / `commit-history` / `commits-by-ticket` SCI tools.
- `rlm.db/db-commit-by-sha` — SHA-prefix lookup of a single commit entity.

### Breaking

- **`rlm/query-env!` opt changes.** Top-level `:on-chunk` and `:on-iteration` are removed. Move them into the `:hooks` map: `{:hooks {:on-chunk ... :on-iteration ...}}`.
- **`rlm/cancel-query!` removed.** Cancellation is caller-owned now: create an `(atom false)`, pass it via `:cancel-atom` opt to `query-env!`, and `(reset! the-atom true)` from any thread to cancel.
- **Env map no longer carries `:cancel-atom`.** Callers that reached into the env to flip cancellation must pass their own atom via the `:cancel-atom` query-env! opt.
- **`rlm.tools` hook engine refactor.** Replaced transient hook dynamic bindings with explicit per-query context threading (`query-ctx`) plus caller-owned atoms (`:cancel-atom`, `:current-iteration-atom`) where mutation is required.
- Env map no longer carries `:custom-bindings-atom` for fns — register-env-fn! writes to the new `:tool-registry-atom` instead. `:custom-bindings-atom` is still used by `register-env-def!` for constants/values.
- Entity extraction transaction pipeline moved out of `rlm.core` into `rlm.data` helper functions (`store-extraction-results!` + normalized entity/relationship tx builders).

### Changed
- `internal/llm.clj` `shared-http-client`: HTTP/1.1 pin now documented as load-bearing for OCR. Mirror note added in `pageindex/vision.clj` above the OCR section.
- `rlm/git.clj` rewritten: **replaced `clojure.java.shell/sh` with JGit interop.** Pure parsers (`parse-commit-message`, `extract-ticket-refs`, `prefix->category`, `commit->entity`, `ingest-commits!`) preserved and unit-tested. New IO surface: `open-repo`, `git-available?`, `read-commits`, `head-info`, `blame`, `commit-diff`, `file-history`, `commit-parents`. The old `read-git-log` / custom `git log --format=sha:%H%n...` string parser is gone.

### Deferred (planned — see `.omc/plans/autopilot-impl.md`)
- Pluggable Q-reward + trajectory scoring through `query-env!`.
- Restore GC + `:iteration.var/schema-version` + re-exec mode — schema change; needs review.
- Flip `:extract-entities?` default to `true` — breaking; needs explicit consent.

## [v0.1.3] - 2026-03-15

### Changed
- feat: validate-data TYPE_REF recursion
- release: update version files for v0.1.2


## [v0.1.2] - 2026-03-12

### Changed
- ci: upgrade deploy workflow with Clojars existence check and version bumps
- docs: update CHANGELOG.md for v0.1.1
- crop logo white space
- Update logo width in README.md
- Update logo size in README.md
- Update README.md
- update logo
- feat(pageindex): add page range
- fix(examples): syntax
- Fix README: subtitle layout, non-breaking function names, and anchor links in table
- Fix CI env vars
- Reproduction
- Questionify and major refactor
- Fix ci/readme configuration
- Add RLM, spec fixes
- Initial commit


## [v0.1.1] - 2026-03-12

### Changed
- crop logo white space
- Update logo width in README.md
- Update logo size in README.md
- Update README.md
- update logo
- feat(pageindex): add page range
- fix(examples): syntax
- Fix README: subtitle layout, non-breaking function names, and anchor links in table
- Fix CI env vars
- Reproduction
- Questionify and major refactor
- Fix ci/readme configuration
- Add RLM, spec fixes
- Initial commit


[Unreleased]: https://github.com/Blockether/svar/compare/v0.7.254...HEAD
[v0.5.3]: https://github.com/Blockether/svar/releases/tag/v0.5.3
[v0.1.1]: https://github.com/Blockether/svar/releases/tag/v0.1.1
[v0.1.2]: https://github.com/Blockether/svar/releases/tag/v0.1.2
[v0.1.3]: https://github.com/Blockether/svar/releases/tag/v0.1.3
[v0.2.0]: https://github.com/Blockether/svar/releases/tag/v0.2.0
[v0.3.0]: https://github.com/Blockether/svar/releases/tag/v0.3.0
[v0.3.1]: https://github.com/Blockether/svar/releases/tag/v0.3.1
[v0.3.2]: https://github.com/Blockether/svar/releases/tag/v0.3.2
[v0.3.3]: https://github.com/Blockether/svar/releases/tag/v0.3.3
[v0.3.4]: https://github.com/Blockether/svar/releases/tag/v0.3.4
[v0.3.5]: https://github.com/Blockether/svar/releases/tag/v0.3.5
[v0.3.6]: https://github.com/Blockether/svar/releases/tag/v0.3.6
[v0.3.8]: https://github.com/Blockether/svar/releases/tag/v0.3.8
[v0.3.9]: https://github.com/Blockether/svar/releases/tag/v0.3.9
[v0.3.10]: https://github.com/Blockether/svar/releases/tag/v0.3.10
[v0.3.11]: https://github.com/Blockether/svar/releases/tag/v0.3.11
[v0.4.0]: https://github.com/Blockether/svar/releases/tag/v0.4.0
[v0.4.1]: https://github.com/Blockether/svar/releases/tag/v0.4.1
[v0.4.2]: https://github.com/Blockether/svar/releases/tag/v0.4.2
[v0.4.3]: https://github.com/Blockether/svar/releases/tag/v0.4.3
[v0.4.4]: https://github.com/Blockether/svar/releases/tag/v0.4.4
[v0.4.5]: https://github.com/Blockether/svar/releases/tag/v0.4.5
[v0.4.6]: https://github.com/Blockether/svar/releases/tag/v0.4.6
[v0.4.7]: https://github.com/Blockether/svar/releases/tag/v0.4.7
[v0.4.8]: https://github.com/Blockether/svar/releases/tag/v0.4.8
[v0.4.9]: https://github.com/Blockether/svar/releases/tag/v0.4.9
[v0.4.10]: https://github.com/Blockether/svar/releases/tag/v0.4.10
[v0.4.11]: https://github.com/Blockether/svar/releases/tag/v0.4.11
[v0.4.12]: https://github.com/Blockether/svar/releases/tag/v0.4.12
[v0.4.13]: https://github.com/Blockether/svar/releases/tag/v0.4.13
[v0.4.15]: https://github.com/Blockether/svar/releases/tag/v0.4.15
[v0.5.0]: https://github.com/Blockether/svar/releases/tag/v0.5.0
[v0.5.1]: https://github.com/Blockether/svar/releases/tag/v0.5.1
[v0.5.2]: https://github.com/Blockether/svar/releases/tag/v0.5.2
[v0.5.4]: https://github.com/Blockether/svar/releases/tag/v0.5.4
[v0.5.5]: https://github.com/Blockether/svar/releases/tag/v0.5.5
[v0.5.6]: https://github.com/Blockether/svar/releases/tag/v0.5.6
[v0.5.7]: https://github.com/Blockether/svar/releases/tag/v0.5.7
[v0.5.8]: https://github.com/Blockether/svar/releases/tag/v0.5.8
[v0.5.9]: https://github.com/Blockether/svar/releases/tag/v0.5.9
[v0.5.10]: https://github.com/Blockether/svar/releases/tag/v0.5.10
[v0.6.0]: https://github.com/Blockether/svar/releases/tag/v0.6.0
[v0.6.1]: https://github.com/Blockether/svar/releases/tag/v0.6.1
[v0.7.0]: https://github.com/Blockether/svar/releases/tag/v0.7.0
[v0.7.1]: https://github.com/Blockether/svar/releases/tag/v0.7.1
[v0.7.2]: https://github.com/Blockether/svar/releases/tag/v0.7.2
[v0.7.3]: https://github.com/Blockether/svar/releases/tag/v0.7.3
[v0.7.4]: https://github.com/Blockether/svar/releases/tag/v0.7.4
[v0.7.5]: https://github.com/Blockether/svar/releases/tag/v0.7.5
[v0.7.6]: https://github.com/Blockether/svar/releases/tag/v0.7.6
[v0.7.7]: https://github.com/Blockether/svar/releases/tag/v0.7.7
[v0.7.8]: https://github.com/Blockether/svar/releases/tag/v0.7.8
[v0.7.9]: https://github.com/Blockether/svar/releases/tag/v0.7.9
[v0.7.10]: https://github.com/Blockether/svar/releases/tag/v0.7.10
[v0.7.11]: https://github.com/Blockether/svar/releases/tag/v0.7.11
[v0.7.12]: https://github.com/Blockether/svar/releases/tag/v0.7.12
[v0.7.13]: https://github.com/Blockether/svar/releases/tag/v0.7.13
[v0.7.14]: https://github.com/Blockether/svar/releases/tag/v0.7.14
[v0.7.15]: https://github.com/Blockether/svar/releases/tag/v0.7.15
[v0.7.16]: https://github.com/Blockether/svar/releases/tag/v0.7.16
[v0.7.17]: https://github.com/Blockether/svar/releases/tag/v0.7.17
[v0.7.18]: https://github.com/Blockether/svar/releases/tag/v0.7.18
[v0.7.19]: https://github.com/Blockether/svar/releases/tag/v0.7.19
[v0.7.20]: https://github.com/Blockether/svar/releases/tag/v0.7.20
[v0.7.21]: https://github.com/Blockether/svar/releases/tag/v0.7.21
[v0.7.22]: https://github.com/Blockether/svar/releases/tag/v0.7.22
[v0.7.23]: https://github.com/Blockether/svar/releases/tag/v0.7.23
[v0.7.25]: https://github.com/Blockether/svar/releases/tag/v0.7.25
[v0.7.26]: https://github.com/Blockether/svar/releases/tag/v0.7.26
[v0.7.27]: https://github.com/Blockether/svar/releases/tag/v0.7.27
[v0.7.28]: https://github.com/Blockether/svar/releases/tag/v0.7.28
[v0.7.29]: https://github.com/Blockether/svar/releases/tag/v0.7.29
[v0.7.30]: https://github.com/Blockether/svar/releases/tag/v0.7.30
[v0.7.31]: https://github.com/Blockether/svar/releases/tag/v0.7.31
[v0.7.32]: https://github.com/Blockether/svar/releases/tag/v0.7.32
[v0.7.33]: https://github.com/Blockether/svar/releases/tag/v0.7.33
[v0.7.35]: https://github.com/Blockether/svar/releases/tag/v0.7.35
[v0.7.36]: https://github.com/Blockether/svar/releases/tag/v0.7.36
[v0.7.38]: https://github.com/Blockether/svar/releases/tag/v0.7.38
[v0.7.39]: https://github.com/Blockether/svar/releases/tag/v0.7.39
[v0.7.40]: https://github.com/Blockether/svar/releases/tag/v0.7.40
[v0.7.41]: https://github.com/Blockether/svar/releases/tag/v0.7.41
[v0.7.42]: https://github.com/Blockether/svar/releases/tag/v0.7.42
[v0.7.44]: https://github.com/Blockether/svar/releases/tag/v0.7.44
[v0.7.45]: https://github.com/Blockether/svar/releases/tag/v0.7.45
[v0.7.46]: https://github.com/Blockether/svar/releases/tag/v0.7.46
[v0.7.47]: https://github.com/Blockether/svar/releases/tag/v0.7.47
[v0.7.48]: https://github.com/Blockether/svar/releases/tag/v0.7.48
[v0.7.49]: https://github.com/Blockether/svar/releases/tag/v0.7.49
[v0.7.51]: https://github.com/Blockether/svar/releases/tag/v0.7.51
[v0.7.52]: https://github.com/Blockether/svar/releases/tag/v0.7.52
[v0.7.53]: https://github.com/Blockether/svar/releases/tag/v0.7.53
[v0.7.54]: https://github.com/Blockether/svar/releases/tag/v0.7.54
[v0.7.55]: https://github.com/Blockether/svar/releases/tag/v0.7.55
[v0.7.56]: https://github.com/Blockether/svar/releases/tag/v0.7.56
[v0.7.57]: https://github.com/Blockether/svar/releases/tag/v0.7.57
[v0.7.58]: https://github.com/Blockether/svar/releases/tag/v0.7.58
[v0.7.59]: https://github.com/Blockether/svar/releases/tag/v0.7.59
[v0.7.60]: https://github.com/Blockether/svar/releases/tag/v0.7.60
[v0.7.61]: https://github.com/Blockether/svar/releases/tag/v0.7.61
[v0.7.62]: https://github.com/Blockether/svar/releases/tag/v0.7.62
[v0.7.63]: https://github.com/Blockether/svar/releases/tag/v0.7.63
[v0.7.64]: https://github.com/Blockether/svar/releases/tag/v0.7.64
[v0.7.65]: https://github.com/Blockether/svar/releases/tag/v0.7.65
[v0.7.66]: https://github.com/Blockether/svar/releases/tag/v0.7.66
[v0.7.67]: https://github.com/Blockether/svar/releases/tag/v0.7.67
[v0.7.68]: https://github.com/Blockether/svar/releases/tag/v0.7.68
[v0.7.69]: https://github.com/Blockether/svar/releases/tag/v0.7.69
[v0.7.70]: https://github.com/Blockether/svar/releases/tag/v0.7.70
[v0.7.71]: https://github.com/Blockether/svar/releases/tag/v0.7.71
[v0.7.72]: https://github.com/Blockether/svar/releases/tag/v0.7.72
[v0.7.73]: https://github.com/Blockether/svar/releases/tag/v0.7.73
[v0.7.74]: https://github.com/Blockether/svar/releases/tag/v0.7.74
[v0.7.75]: https://github.com/Blockether/svar/releases/tag/v0.7.75
[v0.7.76]: https://github.com/Blockether/svar/releases/tag/v0.7.76
[v0.7.77]: https://github.com/Blockether/svar/releases/tag/v0.7.77
[v0.7.78]: https://github.com/Blockether/svar/releases/tag/v0.7.78
[v0.7.79]: https://github.com/Blockether/svar/releases/tag/v0.7.79
[v0.7.80]: https://github.com/Blockether/svar/releases/tag/v0.7.80
[v0.7.81]: https://github.com/Blockether/svar/releases/tag/v0.7.81
[v0.7.82]: https://github.com/Blockether/svar/releases/tag/v0.7.82
[v0.7.83]: https://github.com/Blockether/svar/releases/tag/v0.7.83
[v0.7.84]: https://github.com/Blockether/svar/releases/tag/v0.7.84
[v0.7.85]: https://github.com/Blockether/svar/releases/tag/v0.7.85
[v0.7.86]: https://github.com/Blockether/svar/releases/tag/v0.7.86
[v0.7.87]: https://github.com/Blockether/svar/releases/tag/v0.7.87
[v0.7.88]: https://github.com/Blockether/svar/releases/tag/v0.7.88
[v0.7.89]: https://github.com/Blockether/svar/releases/tag/v0.7.89
[v0.7.90]: https://github.com/Blockether/svar/releases/tag/v0.7.90
[v0.7.91]: https://github.com/Blockether/svar/releases/tag/v0.7.91
[v0.7.93]: https://github.com/Blockether/svar/releases/tag/v0.7.93
[v0.7.95]: https://github.com/Blockether/svar/releases/tag/v0.7.95
[v0.7.96]: https://github.com/Blockether/svar/releases/tag/v0.7.96
[v0.7.97]: https://github.com/Blockether/svar/releases/tag/v0.7.97
[v0.7.98]: https://github.com/Blockether/svar/releases/tag/v0.7.98
[v0.7.99]: https://github.com/Blockether/svar/releases/tag/v0.7.99
[v0.7.100]: https://github.com/Blockether/svar/releases/tag/v0.7.100
[v0.7.101]: https://github.com/Blockether/svar/releases/tag/v0.7.101
[v0.7.102]: https://github.com/Blockether/svar/releases/tag/v0.7.102
[v0.7.103]: https://github.com/Blockether/svar/releases/tag/v0.7.103
[v0.7.104]: https://github.com/Blockether/svar/releases/tag/v0.7.104
[v0.7.105]: https://github.com/Blockether/svar/releases/tag/v0.7.105
[v0.7.106]: https://github.com/Blockether/svar/releases/tag/v0.7.106
[v0.7.107]: https://github.com/Blockether/svar/releases/tag/v0.7.107
[v0.7.109]: https://github.com/Blockether/svar/releases/tag/v0.7.109
[v0.7.110]: https://github.com/Blockether/svar/releases/tag/v0.7.110
[v0.7.111]: https://github.com/Blockether/svar/releases/tag/v0.7.111
[v0.7.112]: https://github.com/Blockether/svar/releases/tag/v0.7.112
[v0.7.113]: https://github.com/Blockether/svar/releases/tag/v0.7.113
[v0.7.114]: https://github.com/Blockether/svar/releases/tag/v0.7.114
[v0.7.115]: https://github.com/Blockether/svar/releases/tag/v0.7.115
[v0.7.116]: https://github.com/Blockether/svar/releases/tag/v0.7.116
[v0.7.117]: https://github.com/Blockether/svar/releases/tag/v0.7.117
[v0.7.118]: https://github.com/Blockether/svar/releases/tag/v0.7.118
[v0.7.119]: https://github.com/Blockether/svar/releases/tag/v0.7.119
[v0.7.120]: https://github.com/Blockether/svar/releases/tag/v0.7.120
[v0.7.123]: https://github.com/Blockether/svar/releases/tag/v0.7.123
[v0.7.124]: https://github.com/Blockether/svar/releases/tag/v0.7.124
[v0.7.125]: https://github.com/Blockether/svar/releases/tag/v0.7.125
[v0.7.126]: https://github.com/Blockether/svar/releases/tag/v0.7.126
[v0.7.127]: https://github.com/Blockether/svar/releases/tag/v0.7.127
[v0.7.128]: https://github.com/Blockether/svar/releases/tag/v0.7.128
[v0.7.129]: https://github.com/Blockether/svar/releases/tag/v0.7.129
[v0.7.130]: https://github.com/Blockether/svar/releases/tag/v0.7.130
[v0.7.131]: https://github.com/Blockether/svar/releases/tag/v0.7.131
[v0.7.132]: https://github.com/Blockether/svar/releases/tag/v0.7.132
[v0.7.133]: https://github.com/Blockether/svar/releases/tag/v0.7.133
[v0.7.134]: https://github.com/Blockether/svar/releases/tag/v0.7.134
[v0.7.135]: https://github.com/Blockether/svar/releases/tag/v0.7.135
[v0.7.136]: https://github.com/Blockether/svar/releases/tag/v0.7.136
[v0.7.137]: https://github.com/Blockether/svar/releases/tag/v0.7.137
[v0.7.138]: https://github.com/Blockether/svar/releases/tag/v0.7.138
[v0.7.139]: https://github.com/Blockether/svar/releases/tag/v0.7.139
[v0.7.140]: https://github.com/Blockether/svar/releases/tag/v0.7.140
[v0.7.141]: https://github.com/Blockether/svar/releases/tag/v0.7.141
[v0.7.142]: https://github.com/Blockether/svar/releases/tag/v0.7.142
[v0.7.143]: https://github.com/Blockether/svar/releases/tag/v0.7.143
[v0.7.144]: https://github.com/Blockether/svar/releases/tag/v0.7.144
[v0.7.145]: https://github.com/Blockether/svar/releases/tag/v0.7.145
[v0.7.146]: https://github.com/Blockether/svar/releases/tag/v0.7.146
[v0.7.147]: https://github.com/Blockether/svar/releases/tag/v0.7.147
[v0.7.148]: https://github.com/Blockether/svar/releases/tag/v0.7.148
[v0.7.149]: https://github.com/Blockether/svar/releases/tag/v0.7.149
[v0.7.150]: https://github.com/Blockether/svar/releases/tag/v0.7.150
[v0.7.151]: https://github.com/Blockether/svar/releases/tag/v0.7.151
[v0.7.152]: https://github.com/Blockether/svar/releases/tag/v0.7.152
[v0.7.154]: https://github.com/Blockether/svar/releases/tag/v0.7.154
[v0.7.155]: https://github.com/Blockether/svar/releases/tag/v0.7.155
[v0.7.156]: https://github.com/Blockether/svar/releases/tag/v0.7.156
[v0.7.157]: https://github.com/Blockether/svar/releases/tag/v0.7.157
[v0.7.159]: https://github.com/Blockether/svar/releases/tag/v0.7.159
[v0.7.160]: https://github.com/Blockether/svar/releases/tag/v0.7.160
[v0.7.161]: https://github.com/Blockether/svar/releases/tag/v0.7.161
[v0.7.162]: https://github.com/Blockether/svar/releases/tag/v0.7.162
[v0.7.163]: https://github.com/Blockether/svar/releases/tag/v0.7.163
[v0.7.164]: https://github.com/Blockether/svar/releases/tag/v0.7.164
[v0.7.165]: https://github.com/Blockether/svar/releases/tag/v0.7.165
[v0.7.166]: https://github.com/Blockether/svar/releases/tag/v0.7.166
[v0.7.167]: https://github.com/Blockether/svar/releases/tag/v0.7.167
[v0.7.168]: https://github.com/Blockether/svar/releases/tag/v0.7.168
[v0.7.169]: https://github.com/Blockether/svar/releases/tag/v0.7.169
[v0.7.170]: https://github.com/Blockether/svar/releases/tag/v0.7.170
[v0.7.171]: https://github.com/Blockether/svar/releases/tag/v0.7.171
[v0.7.172]: https://github.com/Blockether/svar/releases/tag/v0.7.172
[v0.7.173]: https://github.com/Blockether/svar/releases/tag/v0.7.173
[v0.7.174]: https://github.com/Blockether/svar/releases/tag/v0.7.174
[v0.7.175]: https://github.com/Blockether/svar/releases/tag/v0.7.175
[v0.7.176]: https://github.com/Blockether/svar/releases/tag/v0.7.176
[v0.7.177]: https://github.com/Blockether/svar/releases/tag/v0.7.177
[v0.7.178]: https://github.com/Blockether/svar/releases/tag/v0.7.178
[v0.7.179]: https://github.com/Blockether/svar/releases/tag/v0.7.179
[v0.7.180]: https://github.com/Blockether/svar/releases/tag/v0.7.180
[v0.7.181]: https://github.com/Blockether/svar/releases/tag/v0.7.181
[v0.7.182]: https://github.com/Blockether/svar/releases/tag/v0.7.182
[v0.7.183]: https://github.com/Blockether/svar/releases/tag/v0.7.183
[v0.7.184]: https://github.com/Blockether/svar/releases/tag/v0.7.184
[v0.7.185]: https://github.com/Blockether/svar/releases/tag/v0.7.185
[v0.7.186]: https://github.com/Blockether/svar/releases/tag/v0.7.186
[v0.7.187]: https://github.com/Blockether/svar/releases/tag/v0.7.187
[v0.7.188]: https://github.com/Blockether/svar/releases/tag/v0.7.188
[v0.7.189]: https://github.com/Blockether/svar/releases/tag/v0.7.189
[v0.7.190]: https://github.com/Blockether/svar/releases/tag/v0.7.190
[v0.7.191]: https://github.com/Blockether/svar/releases/tag/v0.7.191
[v0.7.192]: https://github.com/Blockether/svar/releases/tag/v0.7.192
[v0.7.193]: https://github.com/Blockether/svar/releases/tag/v0.7.193
[v0.7.194]: https://github.com/Blockether/svar/releases/tag/v0.7.194
[v0.7.195]: https://github.com/Blockether/svar/releases/tag/v0.7.195
[v0.7.196]: https://github.com/Blockether/svar/releases/tag/v0.7.196
[v0.7.197]: https://github.com/Blockether/svar/releases/tag/v0.7.197
[v0.7.198]: https://github.com/Blockether/svar/releases/tag/v0.7.198
[v0.7.199]: https://github.com/Blockether/svar/releases/tag/v0.7.199
[v0.7.200]: https://github.com/Blockether/svar/releases/tag/v0.7.200
[v0.7.201]: https://github.com/Blockether/svar/releases/tag/v0.7.201
[v0.7.202]: https://github.com/Blockether/svar/releases/tag/v0.7.202
[v0.7.203]: https://github.com/Blockether/svar/releases/tag/v0.7.203
[v0.7.204]: https://github.com/Blockether/svar/releases/tag/v0.7.204
[v0.7.205]: https://github.com/Blockether/svar/releases/tag/v0.7.205
[v0.7.206]: https://github.com/Blockether/svar/releases/tag/v0.7.206
[v0.7.207]: https://github.com/Blockether/svar/releases/tag/v0.7.207
[v0.7.208]: https://github.com/Blockether/svar/releases/tag/v0.7.208
[v0.7.209]: https://github.com/Blockether/svar/releases/tag/v0.7.209
[v0.7.210]: https://github.com/Blockether/svar/releases/tag/v0.7.210
[v0.7.211]: https://github.com/Blockether/svar/releases/tag/v0.7.211
[v0.7.212]: https://github.com/Blockether/svar/releases/tag/v0.7.212
[v0.7.213]: https://github.com/Blockether/svar/releases/tag/v0.7.213
[v0.7.214]: https://github.com/Blockether/svar/releases/tag/v0.7.214
[v0.7.215]: https://github.com/Blockether/svar/releases/tag/v0.7.215
[v0.7.216]: https://github.com/Blockether/svar/releases/tag/v0.7.216
[v0.7.217]: https://github.com/Blockether/svar/releases/tag/v0.7.217
[v0.7.218]: https://github.com/Blockether/svar/releases/tag/v0.7.218
[v0.7.219]: https://github.com/Blockether/svar/releases/tag/v0.7.219
[v0.7.220]: https://github.com/Blockether/svar/releases/tag/v0.7.220
[v0.7.221]: https://github.com/Blockether/svar/releases/tag/v0.7.221
[v0.7.222]: https://github.com/Blockether/svar/releases/tag/v0.7.222
[v0.7.223]: https://github.com/Blockether/svar/releases/tag/v0.7.223
[v0.7.224]: https://github.com/Blockether/svar/releases/tag/v0.7.224
[v0.7.225]: https://github.com/Blockether/svar/releases/tag/v0.7.225
[v0.7.226]: https://github.com/Blockether/svar/releases/tag/v0.7.226
[v0.7.227]: https://github.com/Blockether/svar/releases/tag/v0.7.227
[v0.7.228]: https://github.com/Blockether/svar/releases/tag/v0.7.228
[v0.7.229]: https://github.com/Blockether/svar/releases/tag/v0.7.229
[v0.7.230]: https://github.com/Blockether/svar/releases/tag/v0.7.230
[v0.7.231]: https://github.com/Blockether/svar/releases/tag/v0.7.231
[v0.7.232]: https://github.com/Blockether/svar/releases/tag/v0.7.232
[v0.7.233]: https://github.com/Blockether/svar/releases/tag/v0.7.233
[v0.7.234]: https://github.com/Blockether/svar/releases/tag/v0.7.234
[v0.7.235]: https://github.com/Blockether/svar/releases/tag/v0.7.235
[v0.7.236]: https://github.com/Blockether/svar/releases/tag/v0.7.236
[v0.7.237]: https://github.com/Blockether/svar/releases/tag/v0.7.237
[v0.7.238]: https://github.com/Blockether/svar/releases/tag/v0.7.238
[v0.7.239]: https://github.com/Blockether/svar/releases/tag/v0.7.239
[v0.7.240]: https://github.com/Blockether/svar/releases/tag/v0.7.240
[v0.7.241]: https://github.com/Blockether/svar/releases/tag/v0.7.241
[v0.7.242]: https://github.com/Blockether/svar/releases/tag/v0.7.242
[v0.7.243]: https://github.com/Blockether/svar/releases/tag/v0.7.243
[v0.7.244]: https://github.com/Blockether/svar/releases/tag/v0.7.244
[v0.7.245]: https://github.com/Blockether/svar/releases/tag/v0.7.245
[v0.7.246]: https://github.com/Blockether/svar/releases/tag/v0.7.246
[v0.7.247]: https://github.com/Blockether/svar/releases/tag/v0.7.247
[v0.7.248]: https://github.com/Blockether/svar/releases/tag/v0.7.248
[v0.7.249]: https://github.com/Blockether/svar/releases/tag/v0.7.249
[v0.7.250]: https://github.com/Blockether/svar/releases/tag/v0.7.250
[v0.7.251]: https://github.com/Blockether/svar/releases/tag/v0.7.251
[v0.7.252]: https://github.com/Blockether/svar/releases/tag/v0.7.252
[v0.7.253]: https://github.com/Blockether/svar/releases/tag/v0.7.253
[v0.7.254]: https://github.com/Blockether/svar/releases/tag/v0.7.254
