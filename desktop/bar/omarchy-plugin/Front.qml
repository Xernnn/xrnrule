import QtQuick

// GET /api/front from the daemon. Asked every few seconds all day, and every second while something
// counts, so by the shell itself: starting a curl for it each time cost eight times as much.
QtObject {
  id: root

  // As curl's answer was, for RuleModel.read: the body with the status on the last line, and 0, or 1 with no answer.
  signal answered(string text, int exitCode)

  property var asking: null
  property real askedAt: 0

  function ask(port) {
    // One at a time; one the daemon hasn't answered in 2 s is given up.
    if (asking && Date.now() - askedAt < 2000) return
    var last = asking
    asking = null
    if (last) {
      last.abort()
      answered("", 1)
    }
    var x = new XMLHttpRequest()
    x.onreadystatechange = function() {
      if (x.readyState !== XMLHttpRequest.DONE || root.asking !== x) return
      root.asking = null
      root.answered(x.responseText + "\n" + x.status, x.status > 0 ? 0 : 1)
    }
    x.open("GET", "http://127.0.0.1:" + port + "/api/front")
    asking = x
    askedAt = Date.now()
    x.send()
  }
}
