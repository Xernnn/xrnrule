import QtQuick
import Quickshell
import qs.Commons
import qs.Commons as Commons
import qs.Ui
import "RuleModel.js" as Model

// Time left on what's in front, from the xrnrule laptop daemon's GET /api/front. Empty while
// nothing is counting. A click opens the daemon's page.
BarWidget {
  id: root
  moduleName: "@USER@.xrnrule"

  readonly property int port: Model.portOf(setting("port", 47321))
  readonly property color foreground: bar ? bar.foreground : Commons.Color.foreground
  readonly property string fontFamily: bar ? bar.fontFamily : Style.font.family

  property var front: null
  property string status: "checking" // checking | ok | unreachable
  property int misses: 0

  implicitWidth: button.implicitWidth
  implicitHeight: button.implicitHeight
  visible: status === "ok" && Model.barText(front) !== ""

  function refresh() { fetch.ask(port) }

  function heard(r) {
    if (r.kind === "ok") {
      front = r.front
      misses = 0
      status = "ok"
      return
    }
    misses++
    if (misses >= 2) {
      status = "unreachable"
      front = null
    }
  }

  Front {
    id: fetch
    onAnswered: function(text, exitCode) { root.heard(Model.read(text, exitCode)) }
  }

  Timer {
    interval: Model.urgent(root.front) ? 1000 : 5000
    repeat: true
    running: true
    triggeredOnStart: true
    onTriggered: root.refresh()
  }

  WidgetButton {
    id: button
    anchors.fill: parent
    bar: root.bar
    text: (vertical ? Model.shortText(root.front) : Model.barText(root.front)) || "·"
    active: Model.urgent(root.front)
    tooltipText: Model.detail(root.front)
    onPressed: function() {
      Util.execArgv(["xdg-open", "http://127.0.0.1:" + root.port + "/"])
    }
  }
}
