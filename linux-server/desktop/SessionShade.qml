import QtQuick
import QtQuick.Window
import Quickshell
import Quickshell.Hyprland
import Quickshell.Io
import Quickshell.Wayland

// This is a cosmetic layer, never a lock or a substitute for native locking.
ShellRoot {
    id: root
    property string nonce: Quickshell.env("OMAREMOTE_SHADE_NONCE")
    property var outputNames: JSON.parse(Quickshell.env("OMAREMOTE_SHADE_OUTPUTS") || "[]").filter(function(name) {
        return typeof name === "string" && /^(eDP|DP|HDMI|DVI|VGA|LVDS|DSI)-[A-Za-z0-9_.:-]+$/.test(name)
    })
    property string ownerBinary: Quickshell.env("OMAREMOTE_SHADE_OWNER_BINARY") || ""
    property string takeHelper: Quickshell.env("OMAREMOTE_SHADE_TAKE_HELPER") || ""
    property string pythonBinary: Quickshell.env("OMAREMOTE_SHADE_PYTHON") || "/usr/bin/python3"
    property string stateDir: Quickshell.env("OMAREMOTE_SHADE_STATE_DIR") || ""
    property string emblemPath: Quickshell.env("OMAREMOTE_SHADE_EMBLEM") || ""
    property string wallpaperUrl: Quickshell.env("OMAREMOTE_SHADE_WALLPAPER") || ""
    property bool shortcutReady: Quickshell.env("OMAREMOTE_SHADE_SHORTCUT") === "1"
    property string deviceName: ""
    property string generation: "0"
    property string hostInstance: Quickshell.env("OMAREMOTE_SHADE_HOST_INSTANCE") || ""
    readonly property bool visualEnabled: Quickshell.env("OMAREMOTE_SHADE_VISUAL") !== "0"
    readonly property int surfaceCount: surfaces.instances.length
    property bool armed: false
    property string phase: "preparing"
    property bool confirmedActive: false
    property string statusError: shortcutReady ? "" : qsTr("Shortcut unavailable · disconnect the connected device to return control.")
    property real targetOpacity: 0
    property var opaqueScreens: ({})
    property string takeGeneration: ""
    property string takeInstance: ""
    property int unavailableCount: 0
    property int waitingCount: 0
    property int takeCoverTicks: 0
    property int restoringCount: 0
    property bool takeRequestFinished: false
    property bool rearmInFlight: false
    property bool rearmPending: false
    property bool shortcutUnavailable: !shortcutReady
    property int rearmEpoch: 0
    property int rearmStartedEpoch: 0
    readonly property string stateText: phase === "restoring" ? (restoringCount > 8 ? qsTr("Desktop recovery pending") : qsTr("Returning your desktop…")) :
        (confirmedActive ? qsTr("Remote session active") : qsTr("Preparing remote session…"))
    readonly property bool presentedOpaque: {
        if (targetOpacity !== 1 || outputNames.length === 0) return false
        for (var i = 0; i < outputNames.length; ++i) if (!opaqueScreens[outputNames[i]]) return false
        return true
    }

    function allowedScreen(screen) {
        return screen && outputNames.indexOf(String(screen.name)) >= 0 &&
            !String(screen.name).startsWith("OMAREMOTE-") && !String(screen.name).toUpperCase().startsWith("HEADLESS")
    }
    function cover(nextPhase) {
        if (nextPhase === "restoring" && phase !== "restoring") restoringCount = 0
        phase = nextPhase
        armed = true
        if (targetOpacity < 0.999) opaqueScreens = ({})
        targetOpacity = 1
    }
    function dismiss() {
        phase = "closing"
        confirmedActive = false
        targetOpacity = 0
        removeTimer.restart()
    }
    function takeControl() {
        if (!confirmedActive || phase !== "active" || takeProcess.running) return
        takeGeneration = generation
        takeInstance = hostInstance
        takeCoverTicks = 0
        takeRequestFinished = false
        confirmedActive = false
        cover("restoring")
        takeAfterCover.running = true
    }
    function scheduleRearm() {
        if (root.takeHelper === "" || root.stateDir === "") return
        // A config reload discards the live Lua userdata. Do not advertise the
        // shortcut until the nonce/instance-bound helper has restored it.
        root.shortcutReady = false
        root.shortcutUnavailable = true
        root.rearmPending = true
        root.rearmEpoch++
        root.statusError = qsTr("Shortcut unavailable · disconnect the connected device to return control.")
        if (root.confirmedActive && root.phase === "active") rearmTimer.restart()
    }

    Connections {
        target: Hyprland
        function onRawEvent(event) {
            if (event && event.name === "configreloaded") root.scheduleRearm()
        }
    }

    Timer {
        id: rearmTimer
        interval: 150
        repeat: false
        onTriggered: if (!rearmProcess.running && root.confirmedActive && root.phase === "active") {
            root.rearmStartedEpoch = root.rearmEpoch
            root.rearmInFlight = true
            rearmProcess.running = true
        }
    }

    Process {
        id: rearmProcess
        command: ["timeout", "--kill-after=1s", "3s", root.pythonBinary, "-I", root.takeHelper, "--rearm",
                  "--state-dir", root.stateDir, "--owner-binary", root.ownerBinary,
                  "--expected-instance", root.hostInstance]
        stdout: StdioCollector { id: rearmOutput; waitForEnd: true }
        onExited: function(code) {
            root.rearmInFlight = false
            if (root.rearmStartedEpoch !== root.rearmEpoch) {
                root.rearmPending = true
                if (root.confirmedActive && root.phase === "active") rearmTimer.restart()
                return
            }
            root.rearmPending = false
            if (code === 0) {
                root.shortcutReady = true
                root.shortcutUnavailable = false
                root.statusError = ""
            } else {
                root.shortcutReady = false
                root.shortcutUnavailable = true
                root.statusError = qsTr("Shortcut unavailable · disconnect the connected device to return control.")
            }
        }
    }

    Timer {
        interval: !root.visualEnabled && root.unavailableCount >= 8 ? 5000 : 1000; running: root.armed && root.phase !== "closing"; repeat: true
        onTriggered: {
            if (!statusProcess.running) statusProcess.running = true
            if (root.phase === "restoring" && ++root.restoringCount > 8) {
                // Retain recovery intent, but never trap a local user behind
                // an opaque cosmetic window when recovery needs attention.
                root.targetOpacity = 0.46
                root.statusError = qsTr("Desktop recovery needs attention")
            }
            // A host that never confirms a session must not leave an orphan UI.
            if (root.phase === "preparing" || root.phase === "awaiting") {
                root.waitingCount++
                if (root.waitingCount > 20 && root.visualEnabled) root.dismiss()
            }
        }
    }
    Process {
        id: statusProcess
        command: ["timeout", "--kill-after=1s", "2s", root.ownerBinary, "--owner-request", "session-status"]
        stdout: StdioCollector { id: statusOutput; waitForEnd: true }
        onExited: function(code) {
            if (root.phase === "closing") return
            if (code !== 0) {
                root.confirmedActive = false
                if (!root.rearmPending && !root.rearmInFlight && !root.shortcutUnavailable) root.statusError = qsTr("Checking connection…")
                if (++root.unavailableCount >= 8 && root.visualEnabled) root.dismiss()
                return
            }
            try {
                var value = JSON.parse(statusOutput.text)
                var gen = value.generation_text !== undefined ? value.generation_text : value.generation
                if (typeof gen === "number" && Number.isSafeInteger(gen)) gen = String(gen)
                if (value.ok !== true || typeof value.active !== "boolean" ||
                    typeof gen !== "string" || !/^(0|[1-9][0-9]{0,19})$/.test(gen) ||
                    typeof value.instance !== "string" || !/^[0-9a-f]{32}$/.test(value.instance) ||
                    typeof value.recovering !== "boolean" || typeof value.managed !== "boolean") throw "invalid status"
                if (root.hostInstance.length > 0 && root.hostInstance !== value.instance) {
                    root.dismiss(); return
                }
                root.hostInstance = value.instance
                root.generation = gen
                if (!root.rearmPending && !root.rearmInFlight && !root.shortcutUnavailable) root.statusError = ""
                root.unavailableCount = 0
                if (typeof value.device_name === "string") root.deviceName = value.device_name.slice(0, 256)
                if (value.recovering) {
                    root.confirmedActive = false
                    if (root.phase !== "restoring") root.cover("restoring")
                } else if (value.active && value.managed && (root.phase !== "restoring" || root.takeRequestFinished)) {
                    root.confirmedActive = true
                    if (root.phase === "awaiting") root.phase = "active"
                    else if (root.phase === "restoring") {
                        root.phase = "active"; root.targetOpacity = 0.46
                    }
                    if (root.rearmPending && root.phase === "active") rearmTimer.restart()
                } else if (!value.active && !value.recovering &&
                           (root.phase === "active" || root.phase === "restoring")) root.dismiss()
            } catch (error) {
                root.confirmedActive = false
                if (!root.rearmPending && !root.rearmInFlight && !root.shortcutUnavailable) root.statusError = qsTr("Checking connection…")
                if (++root.unavailableCount >= 8 && root.visualEnabled) root.dismiss()
            }
        }
    }
    Timer {
        id: takeAfterCover
        interval: 30; repeat: true
        onTriggered: if (root.presentedOpaque || ++root.takeCoverTicks >= 50) {
            running = false; takeProcess.running = true
        }
    }
    Process {
        id: takeProcess
        command: ["timeout", "--kill-after=1s", "3s", root.ownerBinary, "--owner-request", "take-control",
                  "--generation", root.takeGeneration, "--instance", root.takeInstance]
        stdout: StdioCollector { id: takeOutput; waitForEnd: true }
        onExited: function(code) {
            // A timeout can happen after the host accepted the request. Read
            // status instead of assuming failure or uncovering mid-restoration.
            root.takeRequestFinished = true
            if (code !== 0) root.statusError = qsTr("Checking desktop recovery…")
            statusProcess.running = true
        }
    }
    IpcHandler {
        target: "session-shade"
        function state(): string {
            return JSON.stringify({ok: true, nonce: root.nonce, armed: root.armed,
                opacity: root.targetOpacity, generation: root.generation, presented: root.presentedOpaque,
                phase: root.phase, active: root.confirmedActive, visual: root.visualEnabled, surface_count: root.surfaceCount,
                shortcut_ready: root.shortcutReady, shortcut_unavailable: root.shortcutUnavailable,
                rearm_epoch: root.rearmEpoch, rearm_pending: root.rearmPending || root.rearmInFlight})
        }
        function prepare(expectedNonce: string): string {
            if (expectedNonce !== root.nonce) return "rejected"
            root.cover(root.phase === "active" || root.phase === "restoring" ? "restoring" : "preparing")
            statusProcess.running = true
            return "ok"
        }
        function settle(expectedNonce: string): string {
            if (expectedNonce !== root.nonce) return "rejected"
            root.phase = root.confirmedActive ? "active" : "awaiting"
            root.targetOpacity = 0.46
            statusProcess.running = true
            return "ok"
        }
        function remove(expectedNonce: string): string {
            if (expectedNonce !== root.nonce) return "rejected"
            root.dismiss()
            return "ok"
        }
    }
    // Wallpaper stays opaque at the settled scrim opacity, so handoff motion
    // remains hidden without an extra fixed hold after the workspace moves.
    Timer { id: removeTimer; interval: 260; onTriggered: Qt.quit() }
    Variants {
        id: surfaces
        // Keep the native shortcut/reload watcher without any overlay windows.
        model: root.visualEnabled ? Quickshell.screens : []
        PanelWindow {
            id: surface
            required property var modelData
            screen: modelData
            visible: root.armed && root.allowedScreen(modelData)
            color: "transparent"
            WlrLayershell.namespace: "omaremote-session-shade"
            WlrLayershell.layer: WlrLayer.Overlay
            WlrLayershell.keyboardFocus: WlrKeyboardFocus.None
            exclusionMode: ExclusionMode.Ignore
            anchors { top: true; bottom: true; left: true; right: true }
            // An opaque wallpaper plane hides apps on Hyprland's spare workspace.
            // Its fade follows the cover; only the dark scrim becomes translucent.
            Rectangle {
                anchors.fill: parent
                color: "#152327"
                opacity: Math.min(1, shade.opacity * 4)
                Image {
                    anchors.fill: parent
                    source: root.wallpaperUrl
                    fillMode: Image.PreserveAspectCrop
                    sourceSize.width: Math.min(4096, Math.ceil(surface.width * 2))
                    sourceSize.height: Math.min(4096, Math.ceil(surface.height * 2))
                    asynchronous: true
                }
                MouseArea { anchors.fill: parent; acceptedButtons: Qt.AllButtons }
            }
            Rectangle {
                id: shade
                anchors.fill: parent; color: "#0b1114"; opacity: root.targetOpacity
                Behavior on opacity { NumberAnimation { duration: 220; easing.type: Easing.OutCubic } }
                Connections {
                    target: shade.Window.window
                    function onFrameSwapped() {
                        if (shade.opacity >= 0.999 && root.targetOpacity === 1 && surface.visible) {
                            var screens = Object.assign({}, root.opaqueScreens)
                            screens[String(surface.modelData.name)] = true
                            root.opaqueScreens = screens
                        }
                    }
                }
            }
            Image {
                anchors.centerIn: parent
                source: root.emblemPath ? "file://" + root.emblemPath : ""
                width: Math.min(parent.width, parent.height) * 0.32; height: width
                fillMode: Image.PreserveAspectFit; opacity: 0.16 * Math.min(1, shade.opacity * 3)
            }
            Rectangle {
                id: card
                anchors { horizontalCenter: parent.horizontalCenter; top: parent.top; topMargin: Math.max(20, parent.height * 0.055) }
                width: Math.max(200, Math.min(parent.width - 40, 440)); height: cardContent.implicitHeight + 32
                radius: 4; color: "#e810181b"; border.color: "#416157"; border.width: 1
                opacity: Math.min(1, shade.opacity * 4)
                Column {
                    id: cardContent
                    anchors { fill: parent; margins: 16 }
                    spacing: 8
                    Text { text: "OMAREMOTE"; textFormat: Text.PlainText; color: "#a6df58"; font.pixelSize: 13; font.bold: true }
                    Text { text: root.stateText; textFormat: Text.PlainText; color: "#f0f4ec"; font.pixelSize: 18; font.bold: true; width: parent.width; elide: Text.ElideRight }
                    Text { text: root.statusError || root.deviceName || qsTr("Screen shaded · not locked"); textFormat: Text.PlainText; color: "#b4c2b9"; font.pixelSize: 12; width: parent.width; elide: Text.ElideRight }
                    Text {
                        visible: root.shortcutReady
                        text: qsTr("SUPER + CTRL + ESC")
                        textFormat: Text.PlainText; color: "#a6df58"; font.bold: true; font.pixelSize: 26
                        width: parent.width; wrapMode: Text.WordWrap
                        horizontalAlignment: Text.AlignHCenter
                    }
                    Text {
                        text: root.shortcutReady ? (root.confirmedActive && root.phase === "active"
                            ? qsTr("Press on this computer to disconnect and take back control.")
                            : qsTr("When connected, press this shortcut on this computer to disconnect and take back control."))
                            : qsTr("Disconnect from the connected device to return control.")
                        textFormat: Text.PlainText; color: "#dce8db"; font.pixelSize: 14
                        horizontalAlignment: Text.AlignHCenter
                        width: parent.width; wrapMode: Text.WordWrap
                    }
                }
            }
            // Full input region prevents clicks reaching hidden local apps.
            // The single shared pointer may still be on the remote output.
        }
    }
}
