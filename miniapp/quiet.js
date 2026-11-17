// SMS Forwarder Mini App: silences the console (Specification §13.5).
//
// Telegram's script logs every event it sends or receives, SecureStorage
// values included, and it sends several events while it loads. This classic
// script runs before it, so nothing reaches the console from the first event
// on. warn and error stay: the page never passes secrets to them.
(function () {
  'use strict';
  var noop = function () {};
  try {
    console.log = noop;
    console.info = noop;
    console.debug = noop;
  } catch (e) {
    // Nothing to do: a console that can't be replaced can't be silenced.
  }
})();
