.pragma library

function fallback(message) {
    return { schemaVersion: 1, state: "unavailable", message: message || "Cannot check the host. Open the host app for diagnostics.",
        device: "", instance: "", generation: "", can_open: true, can_disconnect: false };
}

function safeText(value, max) {
    return typeof value === "string" && value.length <= max && !/[\x00-\x1f\x7f-\x9f\u202a-\u202e\u2066-\u2069]/.test(value);
}

function identity(instance, generation) {
    return typeof instance === "string" && /^[0-9a-f]{32}$/.test(instance)
        && typeof generation === "string" && /^[1-9][0-9]{0,19}$/.test(generation)
        && (generation.length < 20 || generation <= "18446744073709551615");
}

function parse(text) {
    if (typeof text !== "string" || text.length > 4096) return fallback();
    try {
        var data = JSON.parse(text);
        var states = ["not-installed", "unavailable", "ready", "connected", "recovering", "attention", "stale", "action"];
        if (!data || data.schemaVersion !== 1 || states.indexOf(data.state) < 0
            || !safeText(data.message, 300) || !safeText(data.device, 256)
            || typeof data.can_open !== "boolean" || typeof data.can_disconnect !== "boolean"
            || typeof data.instance !== "string" || typeof data.generation !== "string") return fallback();
        if (data.can_disconnect && (data.state !== "connected" || !identity(data.instance, data.generation))) return fallback();
        // Do not retain an identity in a state which cannot act on it.
        if (!data.can_disconnect) { data.instance = ""; data.generation = ""; }
        return data;
    } catch (error) { return fallback(); }
}

function title(state) {
    return ({ "not-installed": "Host not installed", "unavailable": "Host unavailable",
        "ready": "Ready to connect", "connected": "Remote session active", "recovering": "Restoring your desktop",
        "attention": "Host needs attention", "stale": "Session changed", "action": "Request sent" })[state] || "Checking host…";
}
