# Chat budgets and compaction

Each conversation configures contextTokens (default131072), maxOutputTokens (automatic or explicitly set), safetyMarginTokens (1024), compaction (drop-oldest or summarize), summaryModel (optional same-provider ID), summaryOutputTokens (2048), reasoning, thinkingTokens, outputTokenField, maximumRounds (32), timeoutMilliseconds (300000) and optional systemPrompt.

Store host, protocol and key per provider. configure patches one conversation. settings returns effective values, overrides and automaticOutput. Model selection fills known context. GLM and models with known output ceilings reserve up to one quarter of context or 32768 tokens, whichever is smaller. Other models default to 4096. Available space and known ceilings bound automatic output. Explicit output overrides persist. Provider switches retain read-only access and reset other overrides. Discovery preserves saved settings and keys.

Available input = min(contextTokens - maxOutputTokens, known maximum input when supplied) - safetyMarginTokens. The actual output cap is sent to the provider as well as reserved. OpenAI defaults to max_completion_tokens; outputTokenField:max_tokens selects that field exclusively for compatible hosts. Anthropic uses max_tokens.

Input estimates include UTF-8 bytes, framing, tools and images. Billing uses provider counts. Known limits use validated provider metadata first, then a bundled exact-ID catalog. Unknown limits remain null. settings includes modelLimits with contextTokens, maxOutputTokens, maxInputTokens and limitsSource (provider, catalog, provider+catalog or unknown). Model discovery is persisted per connection and invalidated on connection edits. Manual budgets and safety margins remain editable.

drop-oldest omits complete old exchanges from outbound context. summarize replaces a completed old prefix with a stored summary/checkpoint, preserving full original transcripts in SQLite. Its request reserves summaryOutputTokens separately. Current user input and its live tool results remain together. An input that cannot fit fails explicitly; it is never silently chopped. Failed summaries preserve original history. A summaryModel must support the configured context limit. Switching provider/model drops incompatible saved reasoning on replay.

reasoning:auto leaves provider defaults. OpenAI explicit efforts are sent as reasoning_effort; actual model support varies. Anthropic supports none (disabled), or low/medium/high/xhigh/max adaptive effort where supported. Explicit Anthropic thinkingTokens requires reasoning:auto, at least1024 and less than maxOutputTokens. Reasoning counts toward provider output budgets. summary requests use default reasoning and no explicit thinking budget.

Output/context cutoff: incomplete. Keep partial text and earlier results. Skip all calls from the cut-off reply. Stop cancels generation. Timeout/max-round exhaustion is visible in failed messages. Completed tool effects are not rolled back. After process death active/executing messages become interrupted; uncertain tool effects are never replayed automatically. Poll read/status and inspect actual results before continuing.

Anthropic thinking signatures, omitted-text blocks and redacted blocks are preserved for tool continuations and later turns. Opaque thinking stays opaque. Toggle supportsVision in Tune. Off by default, it omits images from requests and uses accessibility text for screen explanations.

Later turns retain incomplete, failed, cancelled and interrupted owner requests and completed tool outcomes under either context policy. Unrecorded tool outcomes receive a matching tool_outcome_unknown result for context, never automatic execution. Inspect actual state before retrying a side effect. Pending later requests are excluded from the current context.

Empty tool arguments become `{}`. Malformed nonempty arguments are rejected without execution. Replay preserves rejected text and recorded outcomes in valid JSON, including old conversations after restart. It never reruns past actions.
