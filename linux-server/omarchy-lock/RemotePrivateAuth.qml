import QtQuick
import Quickshell
import Quickshell.Io
import Quickshell.Services.Pam
import Omaremote.Native 1.0

// Lab-only preparation for atomic private entry. This component deliberately
// has no unlock/commit operation. PAM success is held under the native lock;
// an authenticated compositor handoff must be implemented before release.
Item {
    id: adapter
    required property var locker
    required property var passwordContext
    property bool experimentalEnabled: false
    property bool offerToCompositor: false
    property string compositorSocketPath: ""
    property VerifiedNativeChannel verifiedNativeChannel: null
    property VerifiedNativeChannel offerChannel: null
    property double nativeEpoch: 0
    readonly property bool nativePeerVerified: nativeEpoch > 0 && offerChannel !== null && offerChannel === verifiedNativeChannel &&
        offerChannel.active && offerChannel.peerVerified && offerChannel.nativeEpoch === nativeEpoch
    property string hostExecutable: Quickshell.env("HOME") + "/.local/lib/omaremote/omaremote-host"
    readonly property string stateDirectory: Quickshell.env("OMAREMOTE_STATE_DIR") || Quickshell.env("HOME") + "/.config/omaremote"
    property bool directoryReady: false
    property bool socketReady: false
    property int connections: 0
    property int generation: 0
    property var pending: null
    property var conversation: null
    property string secret: ""
    property string phase: "idle"
    signal authenticationReady(string nonce)

    function locked() {
        return typeof locker.currentlyLocked === "function" ? locker.currentlyLocked() : locker.locked === true
    }
    function clear(reason) {
        generation++
        deadline.stop()
        var client = pending
        var context = conversation
        var channel = offerChannel
        pending = null; conversation = null; secret = ""; phase = "idle"
        nativeEpoch = 0; offerChannel = null
        if (channel) channel.cancel()
        if (context) { if (context.active) context.abort(); context.destroy() }
        if (client && client.connected) client.reply(false, reason, true)
    }
    function respond(context) {
        if (context !== conversation || context.epoch !== generation || phase !== "authenticating") return
        if (context.active && context.responseRequired) {
            // Never echo a password into a username/visible prompt or reuse it
            // for an OTP/second challenge. This mode supports one hidden prompt.
            if (context.responseVisible || context.answered) { clear("unsupported_prompt"); return }
            context.answered = true
            var response = secret; secret = ""
            context.respond(response); response = ""
        }
    }
    function settled(context, ok) {
        if (context !== conversation || context.epoch !== generation || phase !== "authenticating") return
        secret = ""
        if (!ok || !pending || !pending.connected || !locked() || !locker.lockRequested || !locker.passwordPamConfigured || locker.authenticatingPassword) {
            clear(ok ? "superseded" : "rejected"); return
        }
        conversation = null; context.destroy()
        deadline.interval = 3000; deadline.restart()
        if (offerToCompositor) {
            phase = "offering"
            if (!compositorSocketPath || !verifiedNativeChannel) {clear("compositor_unavailable");return}
            var client = pending
            var epoch = generation
            offerChannel = verifiedNativeChannel
            if (pending !== client || generation !== epoch || !offerChannel) return
            var started = offerChannel.offer(compositorSocketPath, epoch, client.nonce)
            if (!started && pending === client && generation === epoch) clear("compositor_unavailable")
        } else heldReady()
    }
    function heldReady() {
        if (!pending || !locked() || !locker.lockRequested || !locker.passwordPamConfigured || locker.authenticatingPassword) {clear("superseded");return}
        if (offerToCompositor && !nativePeerVerified) {clear("compositor_unavailable");return}
        var client = pending
        var epoch = generation
        var nonce = client.nonce
        phase = "authenticated-locked"
        client.reply(true, "", false)
        if (pending === client && generation === epoch && phase === "authenticated-locked" &&
            locked() && locker.lockRequested && (!offerToCompositor || nativePeerVerified)) authenticationReady(nonce)
    }
    Connections {
        target: adapter.offerChannel
        function onOfferAcknowledged(nonce, epoch, nativeEpoch) {
            if (!adapter.pending || adapter.phase !== "offering" || epoch !== adapter.generation || nonce !== adapter.pending.nonce) return
            if (!adapter.offerChannel || adapter.offerChannel !== adapter.verifiedNativeChannel || !adapter.offerChannel.active || !adapter.offerChannel.peerVerified ||
                nativeEpoch < 1 || nativeEpoch !== adapter.offerChannel.nativeEpoch) {adapter.clear("compositor_unavailable");return}
            adapter.nativeEpoch = nativeEpoch
            adapter.heldReady()
        }
        function onRejected(category, nonce, epoch) {
            if (adapter.pending && nonce === adapter.pending.nonce && epoch === adapter.generation) adapter.clear("compositor_unavailable")
        }
        function onRevoked(category, nonce, epoch) {
            if (adapter.pending && nonce === adapter.pending.nonce && epoch === adapter.generation) adapter.clear("compositor_unavailable")
        }
        function onStateChanged() {
            if (adapter.pending && adapter.offerToCompositor && adapter.phase === "authenticated-locked" &&
                (!adapter.offerChannel || adapter.offerChannel !== adapter.verifiedNativeChannel || !adapter.offerChannel.active || !adapter.offerChannel.peerVerified ||
                 adapter.offerChannel.nativeEpoch !== adapter.nativeEpoch)) adapter.clear("compositor_unavailable")
        }
    }
    onVerifiedNativeChannelChanged: { if (pending) clear("compositor_unavailable") }
    onCompositorSocketPathChanged: { if (pending && offerToCompositor) clear("compositor_unavailable") }
    onLockerChanged: { if (pending) clear("superseded") }
    onPasswordContextChanged: { if (pending) clear("policy_changed") }
    onOfferToCompositorChanged: { if (pending) clear("policy_changed") }
    onExperimentalEnabledChanged: { if (!experimentalEnabled) clear("disabled") }
    Connections {
        target: adapter.locker
        function onUserNameChanged() { if (adapter.pending) adapter.clear("policy_changed") }
        function onPasswordPamConfiguredChanged() { if (adapter.pending && !adapter.locker.passwordPamConfigured) adapter.clear("policy_changed") }
        function onLockRequestedChanged() { if (adapter.pending && !adapter.locker.lockRequested) adapter.clear("superseded") }
        function onLockedChanged() { if (adapter.pending && !adapter.locked()) adapter.clear("superseded") }
        function onAuthenticatingPasswordChanged() { if (adapter.pending && adapter.locker.authenticatingPassword) adapter.clear("superseded") }
    }
    Connections {
        target: adapter.passwordContext
        function onConfigChanged() { if (adapter.pending) adapter.clear("policy_changed") }
        function onConfigDirectoryChanged() { if (adapter.pending) adapter.clear("policy_changed") }
        function onUserChanged() { if (adapter.pending) adapter.clear("policy_changed") }
    }
    Component {
        id: pamFactory
        PamContext {
            id: context
            property int epoch: 0
            property bool answered: false
            onPamMessage: adapter.respond(context)
            onCompleted: function(result) { adapter.settled(context, result === PamResult.Success) }
            onError: function(error) { adapter.settled(context, false) }
        }
    }
    Timer { id: deadline; onTriggered: adapter.clear("timeout") }
    Process {
        id: prepare
        command: [adapter.hostExecutable, "--prepare-lock-adapter"]
        running: adapter.experimentalEnabled
        stdout: StdioCollector { id: prepared; waitForEnd: true }
        onExited: function(code) { adapter.directoryReady = code === 0 && prepared.text.trim() === "ready" }
    }
    Process {
        id: secure
        command: [adapter.hostExecutable, "--secure-private-auth-adapter"]
        stdout: StdioCollector { id: secured; waitForEnd: true }
        onExited: function(code) { adapter.socketReady = code === 0 && secured.text.trim() === "ready" }
    }
    SocketServer {
        active: adapter.experimentalEnabled && adapter.directoryReady
        path: adapter.stateDirectory + "/desktop/private-auth.sock"
        onActiveStatusChanged: { adapter.socketReady = false; if (active) secure.running = true }
        handler: Socket {
            id: client
            property string buffer: ""
            property string nonce: ""
            property bool received: false
            property bool admitted: false
            function releaseSlot() {
                if (!client.admitted) return
                client.admitted = false
                adapter.connections--
            }
            Component.onDestruction: releaseSlot()
            function reply(ok, reason, close) {
                if (!connected) return
                write(JSON.stringify({protocol:2,nonce:nonce,ok:ok,state:ok ? "authenticated-locked" : "rejected",error:reason}) + "\n")
                flush()
                if (close) connected = false
            }
            function reject(reason) {
                buffer = ""
                if (adapter.pending === client) adapter.clear(reason)
                else reply(false, reason, true)
            }
            onConnectionStateChanged: {
                if (client.connected) {
                    if (!client.admitted) {
                        if (!adapter.socketReady || adapter.connections >= 4) {
                            client.connected = false
                            return
                        }
                        client.admitted = true
                        adapter.connections++
                    }
                    return
                }
                client.releaseSlot()
                client.buffer = ""
                if (adapter.pending === client) {
                    adapter.clear("cancelled")
                }
            }
            property Timer requestTimer: Timer {
                interval: 2000; running: client.admitted && client.connected && !client.received
                onTriggered: client.reject("incomplete")
            }
            parser: SplitParser {
                splitMarker: ""
                onRead: function(data) {
                    if (!client.admitted || !client.connected || !adapter.socketReady) {
                        client.connected = false
                        return
                    }
                    if (client.received || !/^[\x00-\x7f]*$/.test(data) || client.buffer.length + data.length > 4096) {client.reject("invalid");return}
                    client.buffer += data
                    var end = client.buffer.indexOf("\n")
                    if (end < 0) return
                    client.received = true
                    if (end + 1 !== client.buffer.length) {client.reject("invalid");return}
                    var request
                    try {request = JSON.parse(client.buffer.slice(0,end))} catch (_) {client.reject("invalid");return}
                    client.buffer = ""
                    if (!request || Object.keys(request).length !== 5 || request.protocol !== 2 || request.op !== "prepare" ||
                        !/^[a-f0-9]{48}$/.test(request.nonce || "") || request.username !== adapter.locker.userName ||
                        typeof request.password_hex !== "string" || !/^(?:[a-f0-9]{2}){1,1024}$/.test(request.password_hex)) {client.reject("invalid");return}
                    client.nonce = request.nonce
                    var password
                    try {password = decodeURIComponent(request.password_hex.replace(/../g,function(pair){return "%"+pair}))}
                    catch (_) {client.reject("invalid");return}
                    request.password_hex = ""
                    if (!password.length || password.indexOf("\u0000") >= 0) {password="";client.reject("invalid");return}
                    if (!adapter.experimentalEnabled || !adapter.locked() || !adapter.locker.lockRequested ||
                        !adapter.locker.passwordPamConfigured || !adapter.passwordContext.config ||
                        adapter.passwordContext.user !== adapter.locker.userName) {password="";client.reject("unavailable");return}
                    if (adapter.pending || adapter.locker.authenticatingPassword) {password="";client.reject("busy");return}
                    adapter.generation++
                    adapter.pending = client; adapter.secret = password; password = ""; adapter.phase = "authenticating"
                    adapter.conversation = pamFactory.createObject(adapter,{epoch:adapter.generation,
                        config:adapter.passwordContext.config, configDirectory:adapter.passwordContext.configDirectory,
                        user:adapter.passwordContext.user})
                    deadline.interval = 6500; deadline.restart()
                    if (!adapter.conversation || !adapter.conversation.start()) {adapter.clear("unavailable");return}
                    adapter.respond(adapter.conversation)
                }
            }
        }
    }
    Component.onDestruction: adapter.clear("cancelled")
}
