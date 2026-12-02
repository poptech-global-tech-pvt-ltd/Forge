package com.popclub.model;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.popclub.core.Locator;
import java.util.List;
import java.util.Map;

public class Step {
    public String action;
    public String locator;      // accessibilityId (qaTestTag) — first priority
    public String element;      // ElementRepository key
    public String text;         // visible text fallback
    public String resourceId;   // resource-id fallback
    public String bounds;       // "[x1,y1][x2,y2]" fallback
    public int    x;            // coordinate tap fallback
    public int    y;
    public String value;
    public String direction;    // for scroll/swipe
    public List<Locator> locators;
    public int retry;
    public String testCaseId;

    public String dataRef;

    /**
     * Per-step poll timeout in seconds.
     * -1 = inherit the test's {@code defaultTimeout} (set in TestCase YAML).
     * Mirrors Maestro's per-command timeout override.
     * Example: a slow payment screen step can use {@code timeout: 60}.
     */
    public int timeout = -1;

    /**
     * Maximum number of swipes before giving up (used by scrollUntilVisible).
     * -1 = use the action default (15).
     */
    public int maxScrolls = -1;

    // ── Conditional logic (ifPresent / ifNotPresent / ifVarEquals …) ────────────
    /** Nested steps executed when the condition is met (then-branch). */
    public List<Step> steps;
    /** Nested steps executed when the condition is NOT met (else-branch). */
    @JsonProperty("else")
    public List<Step> elseBranch;

    // ── Element existence assertion ───────────────────────────────────────────
    /** If set, verifyElement checks presence (true) or absence (false) of element. */
    public Boolean shouldExist;

    // ── Variable capture ──────────────────────────────────────────────────────
    /** Key name to store captured text under (used by captureText). */
    public String variable;

    // ── Reusable flow call ────────────────────────────────────────────────────
    /** Flow file name (without .yaml) in the flows/ directory. */
    public String flow;
    /** Optional key-value pairs injected as variables before running the flow. */
    public Map<String, String> params;

    // ── API call ──────────────────────────────────────────────────────────────
    /** Service name for callService (e.g. "search.plp"). Resolved via ServiceRegistry. */
    public String service;
    /** Number of times to repeat (used by repeat action). */
    public int times = -1;

    /** Full URL to call (supports ${var} interpolation). */
    public String url;
    /** HTTP method: GET (default), POST, PUT, DELETE, PATCH. */
    public String method;
    /** Request body (for POST/PUT). Supports ${var} interpolation. */
    public String body;
    /** Request headers as key-value pairs. */
    public Map<String, String> headers;
    /**
     * JSON field extraction map: variableName → dot-path (e.g. "data.user.id").
     * Each matched value is stored as a TestContext variable.
     */
    public Map<String, String> extract;

    /**
     * If true, the step does not fail when the element is not found.
     * Useful for transient elements like snackbars/toasts — stores empty string instead.
     */
    public boolean optional = false;

    /**
     * If true, this step is attempted exactly once — no step-level retry, no self-heal
     * retry. Use for non-idempotent mutating actions (type/clearAndType) where a "landed
     * late" timeout followed by a blind retry can run the mutation twice (e.g. the field
     * ends up with the text typed twice) rather than being safely re-attempted.
     */
    public boolean noRetry = false;

    // ── pollUntil (forge-only): poll for the first of several elements to appear ────
    /** Candidate elements to watch for; each is a literal ForgeDriver tag (not resolved via the elements YAML). */
    public List<AnyOf> anyOf;
    /** Name of a flow (androidFlows/&lt;name&gt;.yaml) whose entries are tap-if-present'd on every poll
     *  iteration before re-checking anyOf — lets transient dialogs be dismissed without ending the poll. */
    public String dismissFlow;
    /** Variable name to store the matched branch's {@code as} value under. Reset to "" at the start of each poll. */
    public String resultVar;
    /** Poll deadline in seconds. -1 = default (15s). */
    public int timeoutSec = -1;
    /** Delay between poll iterations in ms. -1 = default (500ms). */
    public int pollMs = -1;
    /** "fail" (default) throws on timeout; "continue" leaves resultVar empty and moves on. */
    public String onTimeout;

    /** One candidate element for pollUntil's anyOf list. */
    public static class AnyOf {
        public String element;
        public String as;
    }

    // ── captureToken ──────────────────────────────────────────────────────────
    /** If true, clears the on-disk token cache before reading — use right after a fresh login. */
    public boolean clearCache = false;
}
