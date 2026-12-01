import QtQuick
import Quickshell
import Quickshell.Io

// Loaded inside a user-owned clone of the native locker. Only submitPassword
// is invoked; the native PAM/compositor flow remains the unlock authority.
Item {
    id: adapter
    required property var locker
    property string hostExecutable: Quickshell.env("HOME") + "/.local/lib/omaremote/omaremote-host"
    readonly property string stateDirectory: Quickshell.env("OMAREMOTE_STATE_DIR") || Quickshell.env("HOME") + "/.config/omaremote"
    property bool directoryReady: false
    property bool socketReady: false
    property var pending: null
    property int authenticationGeneration: 0
    property int ownedGeneration: -1
    property int connections: 0
    property double authStarted: 0

    function locked() {
        return typeof locker.currentlyLocked === "function" ? locker.currentlyLocked() : locker.locked === true
    }

    Connections {
        target: adapter.locker
        function onAuthenticatingPasswordChanged() { adapter.authenticationGeneration++ }
    }

    function cancelOwnedAuthentication() {
        if (adapter.pending && adapter.locker.authenticatingPassword && adapter.ownedGeneration === adapter.authenticationGeneration) {
            if (typeof adapter.locker.omaremoteCancelPassword === "function") adapter.locker.omaremoteCancelPassword()
            else {
                adapter.locker.resetAuthenticationState()
                adapter.locker.startFingerprint()
            }
        }
    }

    function finish(ok, reason) {
        var connection = pending
        pending = null
        ownedGeneration = -1
        if (connection && connection.connected) connection.reply(ok, reason)
    }

    Process {
        id: prepare
        command: [adapter.hostExecutable, "--prepare-lock-adapter"]
        running: true
        stdout: StdioCollector { id: prepareOutput; waitForEnd: true }
        onExited: function(code) { adapter.directoryReady = code === 0 && prepareOutput.text.trim() === "ready" }
    }
    Process {
        id: secure
        command: [adapter.hostExecutable, "--secure-lock-adapter"]
        stdout: StdioCollector { id: secureOutput; waitForEnd: true }
        onExited: function(code) { adapter.socketReady = code === 0 && secureOutput.text.trim() === "ready" }
    }
    SocketServer {
        id: server
        active: adapter.directoryReady
        path: adapter.stateDirectory + "/desktop/unlock.sock"
        onActiveStatusChanged: {
            adapter.socketReady = false
            if (active) secure.running = true
        }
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
            function reply(ok, reason) {
                if (!connected) return
                write(JSON.stringify({protocol: 1, nonce: nonce, ok: ok, error: reason || ""}) + "\n")
                flush()
                connected = false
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
                    adapter.cancelOwnedAuthentication()
                    adapter.finish(false, "cancelled")
                }
            }
            property Timer requestTimer: Timer {
                interval: 2000
                running: client.admitted && client.connected && !client.received
                onTriggered: { client.buffer = ""; client.reply(false, "incomplete") }
            }
            parser: SplitParser {
                // Empty delimiter emits raw chunks, avoiding an unbounded
                // pre-delimiter buffer. The wire request is ASCII, including
                // hex-encoded UTF-8 password bytes, so split characters are safe.
                splitMarker: ""
                onRead: function(data) {
                    if (!client.admitted || !client.connected || !adapter.socketReady) {
                        client.connected = false
                        return
                    }
                    if (client.received || !/^[\x00-\x7f]*$/.test(data) || client.buffer.length + data.length > 4096) {
                        client.buffer = ""; client.reply(false, "invalid"); return
                    }
                    client.buffer += data
                    var end = client.buffer.indexOf("\n")
                    if (end < 0) return
                    client.received = true
                    if (end + 1 !== client.buffer.length) { client.buffer = ""; client.reply(false, "invalid"); return }
                    var request
                    try { request = JSON.parse(client.buffer.slice(0, end)) }
                    catch (_) { client.buffer = ""; client.reply(false, "invalid"); return }
                    client.buffer = ""
                    if (!request || request.protocol !== 1 || !/^[a-f0-9]{48}$/.test(request.nonce || "") ||
                        request.username !== adapter.locker.userName || typeof request.password_hex !== "string" ||
                        !/^(?:[a-f0-9]{2}){1,1024}$/.test(request.password_hex)) { client.reply(false, "invalid"); return }
                    client.nonce = request.nonce
                    var password
                    try { password = decodeURIComponent(request.password_hex.replace(/../g, function(pair) { return "%" + pair })) }
                    catch (_) { client.reply(false, "invalid"); return }
                    request.password_hex = ""
                    if (password.indexOf("\u0000") >= 0 || password.length === 0) { client.reply(false, "invalid"); return }
                    if (adapter.pending || adapter.locker.authenticatingPassword) { client.reply(false, "busy"); return }
                    if (!adapter.locked()) { client.reply(true, ""); return }
                    if (!adapter.locker.lockRequested || !adapter.locker.passwordPamConfigured) { client.reply(false, "unavailable"); return }
                    adapter.pending = client
                    adapter.authStarted = Date.now()
                    try {
                        if (typeof adapter.locker.beginPasswordEntry === "function") adapter.locker.beginPasswordEntry()
                        adapter.locker.submitPassword(password)
                    }
                    catch (_) { password = ""; adapter.finish(false, "unavailable"); return }
                    password = ""
                    adapter.ownedGeneration = adapter.authenticationGeneration
                }
            }
        }
    }
    Timer {
        interval: 50
        repeat: true
        running: adapter.pending !== null
        onTriggered: {
            if (!adapter.locked()) adapter.finish(true, "")
            else if (!adapter.locker.authenticatingPassword) adapter.finish(false, "rejected")
            else if (adapter.authenticationGeneration !== adapter.ownedGeneration) adapter.finish(false, "superseded")
            else if (Date.now() - adapter.authStarted >= 6500) {
                adapter.cancelOwnedAuthentication()
                adapter.finish(false, "timeout")
            }
        }
    }
    Component.onDestruction: { adapter.cancelOwnedAuthentication() }
}
