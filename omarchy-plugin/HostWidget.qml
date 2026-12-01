import QtQuick
import Quickshell
import Quickshell.Io
import qs.Ui
import qs.Commons
import qs.Commons as Commons
import "State.js" as State

BarWidget {
    id: root
    moduleName: "omaremote.host"
    implicitWidth: barSize
    implicitHeight: barSize

    property bool popupOpen: false
    property var status: State.fallback("Checking the Omaremote host…")
    property string actionMessage: ""
    property bool confirming: false
    property string pendingInstance: ""
    property string pendingGeneration: ""
    readonly property string helper: Qt.resolvedUrl("bridge.py").toString().replace(/^file:\/\//, "")
    readonly property bool busy: probe.running
    readonly property int refreshSeconds: Math.max(3, Math.min(60, Number(setting("refreshIntervalSec", 5)) || 5))

    // A closed idle popup needs fewer helper launches. Active sessions and
    // open controls keep the configured interval; opening refreshes immediately.
    readonly property int pollMilliseconds: (popupOpen || status.state === "connected" || status.state === "recovering")
        ? refreshSeconds * 1000 : Math.max(15000, refreshSeconds * 1000)

    function close() {
        var wasOpen = popupOpen;
        popupOpen = false;
        confirming = false;
        if (wasOpen) barButton.forceActiveFocus();
    }
    function refresh() { if (!busy) execute("status"); }
    function execute(action) {
        if (busy) return;
        if (action === "open") close();
        var args = ["/usr/bin/python3", "-I", decodeURIComponent(helper), action];
        if (action === "disconnect") {
            if (!confirming || !State.identity(pendingInstance, pendingGeneration)) return;
            args.push("--instance", pendingInstance, "--generation", pendingGeneration);
            confirming = false;
        }
        probe.action = action;
        probe.received = false;
        actionMessage = "";
        probe.command = args;
        probe.running = true;
    }
    function receive(text) {
        probe.received = true;
        var next = State.parse(text);
        if (probe.action === "status") {
            if (next.instance !== status.instance || next.generation !== status.generation || !next.can_disconnect)
                confirming = false;
            status = next;
        } else {
            actionMessage = next.message;
            // A write invalidates displayed session data until a fresh read.
            if (probe.action === "disconnect") status = State.fallback("Checking session restoration…");
        }
    }
    function confirmDisconnect() {
        if (!busy && status.can_disconnect) {
            pendingInstance = status.instance;
            pendingGeneration = status.generation;
            confirming = true;
        }
    }

    Component.onCompleted: refresh()
    Connections {
        target: root.bar
        function onActivePopoutChanged() {
            if (root.popupOpen && root.bar.activePopout !== root) root.close();
        }
    }
    Connections {
        target: popup
        function onOpenChanged() {
            if (popup.open) Qt.callLater(function() { content.forceActiveFocus(); });
        }
    }
    Timer {
        interval: root.pollMilliseconds
        running: true
        repeat: true
        onTriggered: root.refresh()
    }
    Timer {
        id: watchdog
        interval: 6000
        onTriggered: {
            probe.received = true;
            probe.running = false;
            root.status = State.fallback("The host check timed out. Open the host app for diagnostics.");
            root.confirming = false;
        }
    }
    Process {
        id: probe
        property string action: "status"
        property bool received: false
        onStarted: watchdog.restart()
        stdout: StdioCollector {
            waitForEnd: true
            onStreamFinished: root.receive(text)
        }
        onExited: function(exitCode) {
            watchdog.stop();
            if (exitCode !== 0 || !received) {
                root.status = State.fallback();
                root.confirming = false;
            }
            if (action !== "status") followup.restart();
        }
    }
    Timer { id: followup; interval: 300; onTriggered: root.refresh() }

    BarIconButton {
        id: barButton
        anchors.fill: parent
        bar: root.bar
        text: "󰢹"
        active: root.status.state === "connected"
        tooltipText: "Omaremote · " + State.title(root.status.state)
        onPressed: function(button) {
            if (button === Qt.LeftButton || button === Qt.RightButton) {
                root.popupOpen = !root.popupOpen;
                root.confirming = false;
                if (root.popupOpen) root.refresh();
            }
        }
        Accessible.name: tooltipText
        Accessible.role: Accessible.Button
        activeFocusOnTab: true
        Keys.onSpacePressed: { root.popupOpen = !root.popupOpen; if (root.popupOpen) root.refresh(); }
        Keys.onReturnPressed: { root.popupOpen = !root.popupOpen; if (root.popupOpen) root.refresh(); }
    }

    PopupCard {
        id: popup
        objectName: "omaremotePopup"
        anchorItem: root
        bar: root.bar
        owner: root
        open: root.popupOpen
        grabFocus: open
        contentWidth: fittedContentWidth(Style.space(340))
        contentHeight: fittedContentHeight(content.implicitHeight)

        Flickable {
            anchors.fill: parent
            contentHeight: content.implicitHeight
            clip: true
            Column {
                id: content
                focus: true
                width: parent.width
                spacing: Style.space(12)
                Keys.onEscapePressed: root.close()
                Text {
                    text: "OMAREMOTE"
                    textFormat: Text.PlainText
                    color: Commons.Color.foreground
                    font.family: Style.font.family
                    font.pixelSize: Style.font.body
                    font.bold: true
                }
                Text {
                    width: parent.width
                    text: State.title(root.status.state)
                    textFormat: Text.PlainText
                    wrapMode: Text.WordWrap
                    color: Commons.Color.foreground
                    font.family: Style.font.family
                    font.pixelSize: Style.font.body
                    font.bold: true
                    Accessible.role: Accessible.StaticText
                }
                Text {
                    width: parent.width
                    text: root.status.device
                    visible: text !== ""
                    textFormat: Text.PlainText
                    wrapMode: Text.WrapAnywhere
                    color: Commons.Color.foreground
                    font.family: Style.font.family
                    font.pixelSize: Style.font.body
                }
                Text {
                    width: parent.width
                    text: root.status.message + (root.actionMessage ? "\n\n" + root.actionMessage : "")
                    textFormat: Text.PlainText
                    wrapMode: Text.WordWrap
                    color: Commons.Color.foreground
                    font.family: Style.font.family
                    font.pixelSize: Style.font.body
                }
                Button {
                    width: parent.width
                    text: "Open host app"
                    iconText: "󰢹"
                    focusable: true
                    enabled: !root.busy && root.status.can_open
                    onClicked: root.execute("open")
                    Accessible.name: text
                }
                Button {
                    width: parent.width
                    text: root.busy ? "Checking…" : "Refresh status"
                    iconText: "󰑐"
                    focusable: true
                    enabled: !root.busy
                    onClicked: root.refresh()
                    Accessible.name: text
                }
                Text {
                    width: parent.width
                    visible: root.confirming
                    text: "Disconnect this device and restore the desktop? Your host’s lock-on-exit policy still applies."
                    textFormat: Text.PlainText
                    wrapMode: Text.WordWrap
                    color: Commons.Color.foreground
                    font.family: Style.font.family
                    font.pixelSize: Style.font.body
                }
                Button {
                    width: parent.width
                    visible: root.status.can_disconnect
                    text: root.confirming ? "Confirm disconnect" : "Disconnect device"
                    iconText: "󰅖"
                    focusable: true
                    enabled: !root.busy && root.status.can_disconnect
                    onClicked: root.confirming ? root.execute("disconnect") : root.confirmDisconnect()
                    Accessible.name: text
                }
                Button {
                    width: parent.width
                    visible: root.confirming
                    text: "Keep connected"
                    focusable: true
                    onClicked: root.confirming = false
                    Accessible.name: text
                }
            }
        }
    }
}
