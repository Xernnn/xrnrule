import QtQuick
import Quickshell
import Quickshell.Hyprland
import Quickshell.Io
import Quickshell.Wayland
import qs.Commons
import "RuleModel.js" as Model

// The corner clock for laptop apps: what's left, faint, in the bottom right corner of the window in
// front, as the extension draws it on limited sites. Nothing is drawn while nothing counts, and a
// site is left to the extension. Clicks go through it.
Item {
  id: root

  readonly property int port: 47321
  property var front: null
  property int misses: 0
  readonly property string text: Model.cornerText(front)
  readonly property bool strong: Model.strong(front)
  // Hyprland names the active window only once the focus moves; until then the last focused is it.
  readonly property var win: {
    if (Hyprland.activeToplevel) return Hyprland.activeToplevel.lastIpcObject
    var all = Hyprland.toplevels.values
    for (var i = 0; i < all.length; i++) if (all[i].lastIpcObject && all[i].lastIpcObject.focusHistoryID === 0) return all[i].lastIpcObject
    return null
  }
  readonly property var monitor: Hyprland.focusedMonitor
  readonly property var spot: Model.corner(win, monitor, pill.implicitWidth, pill.implicitHeight)

  function refresh() {
    if (fetch.running) return
    fetch.command = ["curl", "-sS", "--proto", "=http", "-m", "2", "--max-filesize", String(Model.MAX_BODY),
      "-A", "omarchy-xrnrule-corner", "-w", "\n%{http_code}", "http://127.0.0.1:" + port + "/api/front"]
    fetch.running = true
  }

  function heard(r) {
    if (r.kind === "ok") {
      misses = 0
      front = r.front
      // Where the window is now: it may have been moved or resized since.
      if (Model.cornerText(front) !== "") Hyprland.refreshToplevels()
    } else if (++misses >= 2) {
      front = null
    }
  }

  Process {
    id: fetch
    stdout: StdioCollector { id: answer; waitForEnd: true }
    onExited: function(exitCode) { Qt.callLater(function() { root.heard(Model.read(answer.text, exitCode)) }) }
  }

  Timer {
    interval: root.text !== "" ? 1000 : 5000
    repeat: true
    running: true
    triggeredOnStart: true
    onTriggered: root.refresh()
  }

  // Another window in front: the old one's time isn't its own.
  Connections {
    target: Hyprland
    function onRawEvent(event) {
      if (event.name !== "activewindowv2") return
      root.front = null
      settle.restart()
    }
  }
  Timer { id: settle; interval: 400; onTriggered: root.refresh() }

  PanelWindow {
    id: panel
    screen: {
      for (var i = 0; i < Quickshell.screens.length; i++)
        if (root.monitor && Quickshell.screens[i].name === root.monitor.name) return Quickshell.screens[i]
      return null
    }
    visible: root.text !== "" && root.spot !== null && screen !== null
    color: "transparent"
    exclusionMode: ExclusionMode.Ignore
    WlrLayershell.layer: WlrLayer.Overlay
    WlrLayershell.namespace: "xrnrule-corner"
    WlrLayershell.keyboardFocus: WlrKeyboardFocus.None
    mask: Region {}
    anchors { top: true; left: true }
    margins.left: root.spot ? root.spot.x : 0
    margins.top: root.spot ? root.spot.y : 0
    implicitWidth: pill.implicitWidth
    implicitHeight: pill.implicitHeight

    Rectangle {
      id: pill
      anchors.fill: parent
      implicitWidth: row.implicitWidth + 18
      implicitHeight: row.implicitHeight + 10
      radius: height / 2
      color: "#1d2433"
      border { width: 1; color: "#38415a" }
      opacity: root.strong ? 1 : 0.5
      Behavior on opacity { NumberAnimation { duration: Style.duration(180); easing.type: Easing.OutCubic } }

      Row {
        id: row
        anchors.centerIn: parent
        spacing: 7
        Rectangle {
          anchors.verticalCenter: parent.verticalCenter
          width: 7; height: 7; radius: 3.5
          color: Model.dot(root.front)
        }
        Text {
          textFormat: Text.PlainText
          text: root.text
          color: "white"
          font { family: Style.font.family; pixelSize: 13; bold: root.strong }
        }
      }
    }
  }
}
