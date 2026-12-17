package com.bayonetbarontech.lobby.web

/**
 * Hardening always runs. Stream capture (HLS, DASH, plain video) installs its observers only when
 * [LobbyJsBridge.downloadsEnabled] is true for the source currently selected.
 */
object PageScripts {
    fun source(): String = """
        (function () {
          function allowedHosts() {
            try { return JSON.parse(window.LobbyBridge.allowedHosts()); }
            catch (e) { return []; }
          }
          function downloadsEnabled() {
            try { return window.LobbyBridge && window.LobbyBridge.downloadsEnabled() === true; }
            catch (e) { return false; }
          }
          function postPopup(kind) {
            try { window.LobbyBridge.postPopup(kind); } catch (e) {}
          }
          function isFirstParty(host) {
            host = (host || "").toLowerCase();
            if (host.indexOf("www.") === 0) host = host.slice(4);
            var hosts = allowedHosts();
            for (var i = 0; i < hosts.length; i++) {
              var base = String(hosts[i] || "").toLowerCase();
              if (host === base || host.endsWith("." + base)) return true;
            }
            return false;
          }

          if (!window.__lobbyHardeningInstalled) {
            window.__lobbyHardeningInstalled = true;
            try { localStorage.setItem("addies", "false"); } catch (e) {}
            try {
              window.open = function (url) {
                try {
                  if (url) {
                    var dest = new URL(url, location.href);
                    if ((dest.protocol === "https:" || dest.protocol === "http:") && isFirstParty(dest.hostname)) {
                      location.assign(dest.href);
                      return null;
                    }
                  }
                } catch (e) {}
                postPopup("open");
                return null;
              };
            } catch (e) {}
            try { window.showModalDialog = function () { return null; }; } catch (e) {}
            try { window.alert = function () {}; } catch (e) {}
            try { window.prompt = function () { return null; }; } catch (e) {}
            try { window.confirm = function () { return false; }; } catch (e) {}

            document.addEventListener("click", function (event) {
              var node = event.target && event.target.closest ? event.target.closest("a[target],area[target]") : null;
              if (!node) return;
              var target = (node.getAttribute("target") || "").toLowerCase();
              if (target !== "_blank" && target !== "_new" && target !== "blank") return;
              event.preventDefault();
              event.stopPropagation();
              var href = node.href || "";
              try {
                var dest = new URL(href, location.href);
                if ((dest.protocol === "https:" || dest.protocol === "http:") && isFirstParty(dest.hostname)) {
                  location.assign(dest.href);
                  return;
                }
              } catch (e) {}
              postPopup("link");
            }, true);

            document.addEventListener("submit", function (event) {
              var form = event.target;
              if (!form || !form.getAttribute) return;
              var target = (form.getAttribute("target") || "").toLowerCase();
              if (target === "_blank" || target === "_new") {
                event.preventDefault();
                event.stopPropagation();
                postPopup("form");
              }
            }, true);

            try {
              var geo = navigator.geolocation;
              if (geo) {
                var deny = function (_ok, err) {
                  if (typeof err === "function") err({ code: 1, message: "denied", PERMISSION_DENIED: 1 });
                };
                geo.getCurrentPosition = deny;
                geo.watchPosition = function (_ok, err) { deny(null, err); return 0; };
                geo.clearWatch = function () {};
              }
            } catch (e) {}
            try {
              if (window.Notification) {
                Notification.requestPermission = function () { return Promise.resolve("denied"); };
              }
            } catch (e) {}
            try {
              if (navigator.permissions && navigator.permissions.query) {
                var query = navigator.permissions.query.bind(navigator.permissions);
                navigator.permissions.query = function (desc) {
                  var name = desc && desc.name;
                  if (name === "camera" || name === "microphone" || name === "geolocation" || name === "notifications") {
                    return Promise.resolve({ state: "denied", addEventListener: function () {}, removeEventListener: function () {} });
                  }
                  return query(desc);
                };
              }
            } catch (e) {}
          }

          if (!window.__lobbyRemoteInstalled) {
            window.__lobbyRemoteInstalled = true;
            // While the app is in the background with media playing, pages are told they are still visible,
            // so players that pause on visibilitychange keep going. Off again when the app returns.
            var keepVisible = false;
            try {
              var hiddenDesc = Object.getOwnPropertyDescriptor(Document.prototype, "hidden");
              var stateDesc = Object.getOwnPropertyDescriptor(Document.prototype, "visibilityState");
              if (hiddenDesc && hiddenDesc.get && hiddenDesc.configurable) {
                Object.defineProperty(Document.prototype, "hidden", {
                  configurable: true,
                  enumerable: hiddenDesc.enumerable,
                  get: function () { return keepVisible ? false : hiddenDesc.get.call(this); }
                });
              }
              if (stateDesc && stateDesc.get && stateDesc.configurable) {
                Object.defineProperty(Document.prototype, "visibilityState", {
                  configurable: true,
                  enumerable: stateDesc.enumerable,
                  get: function () { return keepVisible ? "visible" : stateDesc.get.call(this); }
                });
              }
            } catch (e) {}
            window.addEventListener("visibilitychange", function (e) {
              if (keepVisible) e.stopImmediatePropagation();
            }, true);
            function findLocalVideo() {
              var fs = document.fullscreenElement || document.webkitFullscreenElement;
              if (fs) {
                if ((fs.tagName || "").toUpperCase() === "VIDEO") return fs;
                if (fs.querySelector) {
                  var inside = fs.querySelector("video");
                  if (inside) return inside;
                }
              }
              var best = null;
              var bestScore = -1;
              function scan(root) {
                if (!root || !root.querySelectorAll) return;
                var vids = root.querySelectorAll("video");
                for (var i = 0; i < vids.length; i++) {
                  var v = vids[i];
                  var r = v.getBoundingClientRect ? v.getBoundingClientRect() : { width: 0, height: 0 };
                  var score = Math.max(0, r.width) * Math.max(0, r.height) + ((!v.paused && !v.ended) ? 1e9 : 0) + (v.readyState > 0 ? 1e6 : 0);
                  if (score > bestScore) { best = v; bestScore = score; }
                }
                var all = root.querySelectorAll("*");
                for (var j = 0; j < all.length; j++) {
                  if (all[j].shadowRoot) scan(all[j].shadowRoot);
                }
              }
              scan(document);
              return best;
            }
            function broadcastCommand(cmd, value) {
              var msg = { __lobbyMediaCmd: cmd, value: value };
              var frames = document.getElementsByTagName("iframe");
              for (var i = 0; i < frames.length; i++) {
                try { frames[i].contentWindow.postMessage(msg, "*"); } catch (e) {}
              }
            }
            function applyMediaCommand(cmd, value) {
              if (cmd === "keepvisible") {
                keepVisible = Number(value) > 0;
                broadcastCommand(cmd, value);
                return;
              }
              var v = (cmd === "seekto" || cmd === "play" || cmd === "pause") && npMedia && npMedia.isConnected ? npMedia : findLocalVideo();
              if (v && (v.readyState > 0 || v.currentSrc || v.src)) {
                try {
                  if (cmd === "seek" && isFinite(v.currentTime)) {
                    var next = v.currentTime + Number(value || 0);
                    if (isFinite(v.duration) && v.duration > 0) {
                      next = Math.min(Math.max(0, next), Math.max(0, v.duration - 0.25));
                    } else {
                      next = Math.max(0, next);
                    }
                    v.currentTime = next;
                  } else if (cmd === "seekto") {
                    var to = Math.max(0, Number(value) || 0);
                    if (isFinite(v.duration) && v.duration > 0) to = Math.min(to, Math.max(0, v.duration - 0.25));
                    v.currentTime = to;
                  } else if (cmd === "play" || (cmd === "toggle" && v.paused)) {
                    var p = v.play();
                    if (p && p.catch) p.catch(function () {});
                  } else if (cmd === "pause" || cmd === "toggle") {
                    v.pause();
                  } else if (cmd === "mute") {
                    v.muted = !v.muted;
                  }
                } catch (e) {}
              }
              broadcastCommand(cmd, value);
            }
            function parentEl(node) {
              if (!node) return null;
              if (node.parentElement) return node.parentElement;
              var root = node.getRootNode && node.getRootNode();
              if (root && root.host) return root.host;
              return null;
            }
            function playerShell(video) {
              var node = parentEl(video);
              for (var i = 0; i < 6 && node && node !== document.body && node !== document.documentElement; i++) {
                if (node.querySelector && node.querySelector("button, [role='button'], [role='slider']")) return node;
                node = parentEl(node);
              }
              return video;
            }
            function enterFullscreen() {
              var fs = document.fullscreenElement || document.webkitFullscreenElement;
              if (fs) return;
              var v = findLocalVideo();
              var target = v ? playerShell(v) : null;
              var entered = false;
              if (target) {
                try {
                  if (target.requestFullscreen) { target.requestFullscreen(); entered = true; }
                  else if (target.webkitRequestFullscreen) { target.webkitRequestFullscreen(); entered = true; }
                } catch (e) {}
              }
              if (!entered) broadcastCommand("fullscreen", 0);
            }
            function exitFullscreen() {
              var fs = document.fullscreenElement || document.webkitFullscreenElement;
              if (!fs) return;
              try {
                if (document.exitFullscreen) document.exitFullscreen();
                else if (document.webkitExitFullscreen) document.webkitExitFullscreen();
              } catch (e) {}
              broadcastCommand("exitfs", 0);
            }
            function toggleFullscreen() {
              var fs = document.fullscreenElement || document.webkitFullscreenElement;
              if (fs) exitFullscreen();
              else enterFullscreen();
            }
            function changeVolume(delta) {
              var v = findLocalVideo();
              if (v && (v.readyState > 0 || v.currentSrc || v.src)) {
                var next = Math.min(1, Math.max(0, Number(v.volume) + Number(delta || 0)));
                v.volume = next;
                v.muted = next === 0;
              }
              broadcastCommand("volume", delta);
            }
            function revealControls(root) {
              if (!root) return;
              try {
                var box = root.getBoundingClientRect();
                root.dispatchEvent(new MouseEvent("mousemove", {
                  bubbles: true,
                  cancelable: true,
                  clientX: box.left + box.width / 2,
                  clientY: box.top + Math.max(8, box.height - 24)
                }));
              } catch (e) {}
              if (!root.querySelectorAll) return;
              var bars = root.querySelectorAll(".vjs-user-inactive, .jw-flag-user-inactive, .plyr--hide-controls");
              for (var i = 0; i < bars.length; i++) {
                bars[i].classList.remove("vjs-user-inactive", "jw-flag-user-inactive", "plyr--hide-controls");
                bars[i].classList.add("vjs-user-active", "jw-flag-user-active");
              }
            }
            function controlButtons(root) {
              var found = [];
              var selector = "button, a[href], [role='button'], [role='slider'], [role='menuitem'], input, select";
              function walk(node) {
                if (!node || !node.querySelectorAll) return;
                var nodes = node.querySelectorAll(selector);
                for (var i = 0; i < nodes.length; i++) {
                  var el = nodes[i];
                  if (el.disabled) continue;
                  if ((el.tagName || "").toUpperCase() === "VIDEO") continue;
                  var tab = el.getAttribute && el.getAttribute("tabindex");
                  if (tab === "-1") continue;
                  var rect = el.getBoundingClientRect ? el.getBoundingClientRect() : null;
                  if (!rect || rect.width < 8 || rect.height < 8) continue;
                  var style = window.getComputedStyle(el);
                  if (style.display === "none" || style.visibility === "hidden") continue;
                  found.push(el);
                }
                var all = node.querySelectorAll("*");
                for (var j = 0; j < all.length; j++) {
                  if (all[j].shadowRoot) walk(all[j].shadowRoot);
                }
              }
              walk(root);
              return found;
            }
            function markFocused(el) {
              var previous = window.__lobbyFocused;
              if (previous && previous !== el) previous.style.outline = window.__lobbyFocusedOutline || "";
              window.__lobbyFocused = el;
              window.__lobbyFocusedOutline = el.style.outline;
              el.style.outline = "3px solid #95FF50";
              el.style.outlineOffset = "2px";
              try { el.focus(); } catch (e) {}
            }
            function moveFocus(root, dir) {
              revealControls(root);
              var items = controlButtons(root);
              if (!items.length) return false;
              var current = document.activeElement;
              var index = items.indexOf(current);
              if (index < 0 && window.__lobbyFocused && items.indexOf(window.__lobbyFocused) >= 0) {
                current = window.__lobbyFocused;
                index = items.indexOf(current);
              }
              if (index < 0) {
                markFocused(items[0]);
                return true;
              }
              var rect = current.getBoundingClientRect();
              var cx = rect.left + rect.width / 2;
              var cy = rect.top + rect.height / 2;
              var best = null;
              var bestScore = Infinity;
              for (var i = 0; i < items.length; i++) {
                var el = items[i];
                if (el === current) continue;
                var next = el.getBoundingClientRect();
                var dx = (next.left + next.width / 2) - cx;
                var dy = (next.top + next.height / 2) - cy;
                var along = dir === "left" ? -dx : dir === "right" ? dx : dir === "up" ? -dy : dy;
                var across = dir === "left" || dir === "right" ? Math.abs(dy) : Math.abs(dx);
                if (along < 8) continue;
                var score = along + across * 3;
                if (score < bestScore) { bestScore = score; best = el; }
              }
              if (!best) return true;
              markFocused(best);
              return true;
            }
            function activateFocused() {
              var el = window.__lobbyFocused || document.activeElement;
              if (!el || el === document.body || el === document.documentElement) return false;
              if ((el.tagName || "").toUpperCase() === "VIDEO") return false;
              try { el.click(); } catch (e) { return false; }
              return true;
            }
            function navigateUi(dir) {
              var fs = document.fullscreenElement || document.webkitFullscreenElement;
              if (!fs) return;
              if ((fs.tagName || "").toUpperCase() === "IFRAME") {
                broadcastCommand("nav", dir);
                return;
              }
              if (!moveFocus(fs, dir)) broadcastCommand("nav", dir);
            }
            function runRemoteKey(name) {
              if (name === "left" || name === "right" || name === "up" || name === "down") navigateUi(name);
              else if (name === "select") {
                if (!activateFocused()) broadcastCommand("activate", 0);
              }
              else if (name === "play") applyMediaCommand("toggle", 0);
              else if (name === "resume") applyMediaCommand("play", 0);
              else if (name === "pause") applyMediaCommand("pause", 0);
              else if (name === "seekback") applyMediaCommand("seek", -10);
              else if (name === "seekfwd") applyMediaCommand("seek", 10);
              else if (name === "mute") applyMediaCommand("mute", 0);
            }
            window.__lobbySeek = function (delta) { applyMediaCommand("seek", delta); };
            window.__lobbyTransport = function (mode) { applyMediaCommand(mode, 0); };
            window.__lobbyMute = function () { applyMediaCommand("mute", 0); };
            window.__lobbyFullscreen = toggleFullscreen;
            window.__lobbyEnterFullscreen = enterFullscreen;
            window.__lobbyExitFullscreen = exitFullscreen;
            window.__lobbyRemoteKey = function (name) { runRemoteKey(String(name || "")); };
            window.__lobbyMedia = function (cmd, value) { applyMediaCommand(String(cmd || ""), Number(value) || 0); };

            // Android "now playing": report this frame's active media element to the app.
            var npFrameId = Math.random().toString(36).slice(2) + Date.now().toString(36);
            var npMedia = null;
            var npLastKey = "";
            var npLastSent = 0;
            var npLastScan = 0;
            function npActiveMedia() {
              if (npMedia && npMedia.isConnected && (npMedia.readyState > 0 || npMedia.currentSrc || npMedia.src)) return npMedia;
              // A full scan walks shadow roots, so it runs at most every 10 s between media events.
              var now = Date.now();
              if (now - npLastScan < 10000) return null;
              npLastScan = now;
              var v = findLocalVideo();
              if (!v) {
                var audios = document.querySelectorAll("audio");
                for (var i = 0; i < audios.length; i++) {
                  if (!audios[i].paused) { v = audios[i]; break; }
                }
              }
              npMedia = v || null;
              return npMedia;
            }
            function npArtwork(md, v) {
              try {
                if (md && md.artwork && md.artwork.length) {
                  var bestArt = null;
                  var bestSize = -1;
                  for (var i = 0; i < md.artwork.length; i++) {
                    var a = md.artwork[i];
                    if (!a || !a.src) continue;
                    var size = 0;
                    var m = /(\d+)x(\d+)/.exec(String(a.sizes || ""));
                    if (m) size = Number(m[1]) * Number(m[2]);
                    if (size > bestSize) { bestSize = size; bestArt = a.src; }
                  }
                  if (bestArt) return new URL(bestArt, location.href).href;
                }
                if (v && v.poster) return new URL(v.poster, location.href).href;
              } catch (e) {}
              return "";
            }
            function npState() {
              var v = npActiveMedia();
              if (!v || !(v.readyState > 0 || v.currentSrc || v.src)) return null;
              if (v.muted && v.loop) return null; // previews and ads
              var md = null;
              try { md = navigator.mediaSession && navigator.mediaSession.metadata; } catch (e) {}
              var duration = Number(v.duration);
              return {
                frameId: npFrameId,
                playing: !v.paused && !v.ended,
                ended: !!v.ended,
                buffering: !v.paused && !v.ended && v.readyState < 3,
                position: Number(v.currentTime) || 0,
                duration: isFinite(duration) && duration > 0 ? duration : -1,
                rate: Number(v.playbackRate) || 1,
                title: md && md.title ? String(md.title) : "",
                artist: md && md.artist ? String(md.artist) : "",
                album: md && md.album ? String(md.album) : "",
                artwork: npArtwork(md, v),
                pageTitle: String(document.title || ""),
                isMainFrame: window === window.top
              };
            }
            function npPost(state) {
              try { window.LobbyBridge.postMedia(JSON.stringify(state)); } catch (e) {}
            }
            function npReport(force) {
              var s = npState();
              if (!s) {
                if (npLastKey !== "" && npLastKey !== "none") npPost({ frameId: npFrameId, gone: true });
                npLastKey = "none";
                return;
              }
              var key = [s.playing, s.ended, s.buffering, s.duration, s.rate, s.title, s.artist, s.album, s.artwork, s.pageTitle].join("|");
              var now = Date.now();
              // Position is extrapolated natively; resync it every 5 s while playing.
              if (!force && key === npLastKey && !(s.playing && now - npLastSent >= 5000)) return;
              npLastKey = key;
              npLastSent = now;
              npPost(s);
            }
            var npEvents = ["play", "playing", "pause", "ended", "seeked", "ratechange", "loadedmetadata", "durationchange", "emptied", "waiting"];
            for (var ne = 0; ne < npEvents.length; ne++) {
              document.addEventListener(npEvents[ne], function (e) {
                var t = e && e.target;
                var tag = t && t.tagName ? String(t.tagName).toUpperCase() : "";
                if (tag === "VIDEO" || tag === "AUDIO") {
                  if (t.muted && t.loop) return; // previews and ads
                  // The element that just started playing becomes this frame's active one.
                  if (e.type === "play" || e.type === "playing" || !npMedia || !npMedia.isConnected) npMedia = t;
                  if (t !== npMedia) return;
                }
                npReport(true);
              }, true);
            }
            setInterval(function () { npReport(false); }, 2000);
            window.addEventListener("pagehide", function () {
              if (npLastKey !== "" && npLastKey !== "none") npPost({ frameId: npFrameId, gone: true });
              npLastKey = "none";
            }, true);
            function fullscreenShortcut(e) {
              var k = e.key || "";
              var c = e.code || "";
              var kc = e.keyCode || 0;
              var exit = k === "F10" || c === "F10" || kc === 121 || kc === 140;
              var enter = k === "F11" || c === "F11" || kc === 122 || kc === 141;
              if (!exit && !enter) return;
              if (e.repeat) return;
              e.preventDefault();
              e.stopPropagation();
              if (e.type !== "keydown") return;
              if (exit) exitFullscreen();
              else enterFullscreen();
            }
            window.addEventListener("keydown", fullscreenShortcut, true);
            window.addEventListener("keyup", fullscreenShortcut, true);
            window.addEventListener("message", function (e) {
              var d = e && e.data;
              if (!d || typeof d !== "object" || !d.__lobbyMediaCmd) return;
              if (d.__lobbyMediaCmd === "fullscreen") {
                enterFullscreen();
                return;
              }
              if (d.__lobbyMediaCmd === "exitfs") {
                try {
                  if (document.exitFullscreen) document.exitFullscreen();
                  else if (document.webkitExitFullscreen) document.webkitExitFullscreen();
                } catch (err) {}
                return;
              }
              if (d.__lobbyMediaCmd === "volume") {
                var clip = findLocalVideo();
                if (clip && (clip.readyState > 0 || clip.currentSrc || clip.src)) {
                  var level = Math.min(1, Math.max(0, Number(clip.volume) + Number(d.value || 0)));
                  clip.volume = level;
                  clip.muted = level === 0;
                }
                return;
              }
              if (d.__lobbyMediaCmd === "nav") {
                moveFocus(document.body, d.value);
                return;
              }
              if (d.__lobbyMediaCmd === "activate") {
                activateFocused();
                return;
              }
              applyMediaCommand(d.__lobbyMediaCmd, d.value);
            });

            function isEditable(el) {
              if (!el) return false;
              var tag = (el.tagName || "").toUpperCase();
              return tag === "INPUT" || tag === "TEXTAREA" || tag === "SELECT" || !!el.isContentEditable;
            }
            function inFullscreen() {
              return !!(document.fullscreenElement || document.webkitFullscreenElement);
            }
            function onKey(e) {
              var k = e.key || "";
              var kc = e.keyCode || 0;
              if (k === "MediaRewind" || kc === 227) {
                e.preventDefault();
                e.stopImmediatePropagation();
                if (e.type === "keydown") applyMediaCommand("seek", -10);
                return;
              }
              if (k === "MediaFastForward" || kc === 228) {
                e.preventDefault();
                e.stopImmediatePropagation();
                if (e.type === "keydown") applyMediaCommand("seek", 10);
                return;
              }
              if (k === "MediaPlayPause" || kc === 179) {
                e.preventDefault();
                e.stopImmediatePropagation();
                if (e.type === "keydown" && !e.repeat) applyMediaCommand("toggle", 0);
                return;
              }
              var isArrow = k === "ArrowLeft" || k === "ArrowRight" || k === "ArrowUp" || k === "ArrowDown" || kc === 37 || kc === 38 || kc === 39 || kc === 40;
              if (isArrow && inFullscreen() && !isEditable(e.target)) {
                e.preventDefault();
                e.stopImmediatePropagation();
                if (e.type !== "keydown" || e.repeat) return;
                var dir = (k === "ArrowLeft" || kc === 37) ? "left" : (k === "ArrowRight" || kc === 39) ? "right" : (k === "ArrowUp" || kc === 38) ? "up" : "down";
                navigateUi(dir);
                return;
              }
              var isArrowH = k === "ArrowLeft" || k === "ArrowRight" || kc === 37 || kc === 39;
              if (isArrowH && !inFullscreen() && !isEditable(e.target)) {
                e.stopImmediatePropagation();
              }
            }
            window.addEventListener("keydown", onKey, true);
            window.addEventListener("keyup", onKey, true);
            window.addEventListener("keypress", onKey, true);
          }

          if (!downloadsEnabled()) return;
          if (window.__lobbyHLSCaptureInstalled) return;
          window.__lobbyHLSCaptureInstalled = true;

          // Candidate on this page: {url, format: hls|file|dash, kind: master|variant|unknown, priority}.
          var best = null;
          // Every URL a captured master playlist lists (variants, audio, I-frames): never a candidate itself.
          var masterChildren = {};
          var lastSentKey = null;
          var pageKey = currentPage();
          var PRIORITY = { hls: 3, file: 2, dash: 1 };
          var READ_LIMIT = 1048576;

          function currentPage() {
            var here = String(location.href || "");
            var hash = here.indexOf("#");
            return hash === -1 ? here : here.slice(0, hash);
          }
          function httpURL(raw) {
            if (!raw || typeof raw !== "string") return null;
            raw = raw.trim();
            if (raw.indexOf("blob:") === 0 || raw.indexOf("data:") === 0 || raw.indexOf("mediasource:") === 0) return null;
            try {
              var parsed = new URL(raw, document.baseURI || location.href);
              if (parsed.protocol !== "https:" && parsed.protocol !== "http:") return null;
              return parsed.href;
            } catch (e) { return null; }
          }
          /** Format from the URL alone; null when the URL doesn't say (a plain video or a disguised playlist). */
          function formatFromURL(url) {
            try {
              var parsed = new URL(url);
              var path = parsed.pathname.toLowerCase();
              var search = parsed.search.toLowerCase();
              if (/\.m3u8?(\/|${'$'})/.test(path) || search.indexOf(".m3u8") !== -1) return "hls";
              if (/\.mpd(\/|${'$'})/.test(path) || search.indexOf(".mpd") !== -1) return "dash";
            } catch (e) {}
            return null;
          }
          function classifyPlaylistURL(urlString) {
            try {
              var parsed = new URL(urlString);
              var lower = (parsed.pathname + parsed.search).toLowerCase();
              if (/(^|[\/_\-.])(master|manifest|multivariant)([\/_\-.]|${'$'})/i.test(lower)) return "master";
              if (/(chunklist|rendition|variant|prog_index|index_[0-9]+|stream_[0-9]+|[\/_\-](240|360|480|540|720|1080|1440|2160)p?[\/_\-.]|audio|subtitles|captions)/i.test(lower)) return "variant";
            } catch (e) {}
            return "unknown";
          }
          function currentTitle() {
            try {
              if (window === window.top && document.title) return String(document.title).trim();
            } catch (e) {}
            return String(document.title || "").trim();
          }
          function addChild(ref, base) {
            try { masterChildren[new URL(ref, base).href] = true; } catch (e) {}
          }
          function rememberChildren(body, baseURL) {
            var lines = String(body).split(/\r?\n/);
            for (var i = 0; i < lines.length; i++) {
              var line = lines[i].trim();
              if (!line) continue;
              if (line.charAt(0) === "#") {
                if (/^#EXT-X-(MEDIA|I-FRAME-STREAM-INF):/i.test(line)) {
                  var m = /URI="([^"]+)"/i.exec(line);
                  if (m) addChild(m[1], baseURL);
                }
                continue;
              }
              addChild(line, baseURL);
            }
          }
          function send() {
            if (!best) return;
            var title = currentTitle();
            var key = best.url + "|" + best.format + "|" + best.kind + "|" + title + "|" + pageKey;
            if (key === lastSentKey) return;
            lastSentKey = key;
            try {
              window.LobbyBridge.postHls(JSON.stringify({
                url: best.url,
                format: best.format,
                kind: best.kind,
                title: title,
                pageURL: String(location.href || ""),
                isMainFrame: (window === window.top)
              }));
            } catch (e) {}
          }
          function report(rawURL, format, kind) {
            if (!downloadsEnabled()) return;
            var url = httpURL(rawURL);
            if (!url) return;
            var here = currentPage();
            if (here !== pageKey) {
              // SPA navigation: a new page, so any format may become the candidate again.
              pageKey = here;
              best = null;
              masterChildren = {};
              lastSentKey = null;
            }
            if (masterChildren[url]) return;
            if (format === "hls" && kind === "unknown") kind = classifyPlaylistURL(url);
            var priority = PRIORITY[format] || 0;
            if (best && best.url !== url) {
              if (priority < best.priority) return;
              if (format === "hls" && best.format === "hls" && best.kind === "master" && kind !== "master") return;
            }
            if (best && best.url === url && priority < best.priority) return;
            best = { url: url, format: format, kind: kind, priority: priority };
            send();
          }
          /** Identifies a playlist or manifest by its content, whatever its URL looks like. */
          function inspectText(text, url) {
            if (typeof text !== "string" || !text || !url) return;
            var head = text.slice(0, 2048).replace(/^\uFEFF/, "").replace(/^\s+/, "");
            if (head.indexOf("#EXTM3U") === 0) {
              var isMaster = text.indexOf("#EXT-X-STREAM-INF") !== -1;
              if (isMaster) rememberChildren(text, url);
              report(url, "hls", isMaster ? "master" : "variant");
            } else if (/<MPD[\s>]/.test(head)) {
              report(url, "dash", "unknown");
            }
          }
          /** Only small, text-like bodies are read, so video segments are never buffered twice. */
          function worthReading(contentType, length) {
            var type = String(contentType || "").toLowerCase();
            if (/mpegurl|dash\+xml/.test(type)) return true;
            if (/text\/(html|css|javascript)|javascript|json|image\/|video\/|audio\/|font\//.test(type)) return false;
            if (type.indexOf("text/") === 0 || type.indexOf("xml") !== -1) return length < 0 || length <= READ_LIMIT;
            if (type === "" || type.indexOf("application/octet-stream") === 0 || type.indexOf("binary/octet-stream") === 0) {
              return length > 0 && length <= READ_LIMIT;
            }
            return false;
          }
          function lengthOf(raw) {
            var n = Number(raw);
            return isFinite(n) && n > 0 ? n : -1;
          }
          try {
            if (typeof window.fetch === "function" && !window.fetch.__lobbyWrapped) {
              var originalFetch = window.fetch;
              var wrappedFetch = function (input) {
                var pending = originalFetch.apply(this, arguments);
                try {
                  pending.then(function (response) {
                    try {
                      if (!response || !response.ok || !downloadsEnabled()) return;
                      if (!worthReading(response.headers.get("content-type"), lengthOf(response.headers.get("content-length")))) return;
                      var url = response.url || (typeof input === "string" ? input : (input && input.url));
                      response.clone().text().then(function (body) { inspectText(body, httpURL(url)); }, function () {});
                    } catch (e) {}
                  }, function () {});
                } catch (e) {}
                return pending;
              };
              wrappedFetch.__lobbyWrapped = true;
              window.fetch = wrappedFetch;
            }
          } catch (e) {}
          try {
            var XHR = window.XMLHttpRequest;
            if (XHR && XHR.prototype && !XHR.prototype.__lobbyWrapped) {
              XHR.prototype.__lobbyWrapped = true;
              var originalOpen = XHR.prototype.open;
              XHR.prototype.open = function (method, url) {
                try { this.__lobbyURL = url; } catch (e) {}
                return originalOpen.apply(this, arguments);
              };
              var originalSend = XHR.prototype.send;
              XHR.prototype.send = function () {
                var xhr = this;
                try {
                  xhr.addEventListener("load", function () {
                    try {
                      if (xhr.status < 200 || xhr.status >= 300 || !downloadsEnabled()) return;
                      var url = httpURL(xhr.responseURL || String(xhr.__lobbyURL || ""));
                      var type = xhr.responseType;
                      if (type === "" || type === "text") {
                        // Already in memory as text: only the first characters are examined.
                        inspectText(xhr.responseText, url);
                      } else if (type === "arraybuffer" && xhr.response && xhr.response.byteLength <= READ_LIMIT) {
                        var bytes = new Uint8Array(xhr.response, 0, Math.min(64, xhr.response.byteLength));
                        var start = "";
                        for (var i = 0; i < bytes.length; i++) start += String.fromCharCode(bytes[i]);
                        start = start.replace(/^\xEF\xBB\xBF/, "").replace(/^\s+/, "");
                        if (start.indexOf("#EXTM3U") === 0 || start.indexOf("<MPD") !== -1 || start.indexOf("<?xml") === 0) {
                          inspectText(new TextDecoder("utf-8").decode(xhr.response), url);
                        }
                      }
                    } catch (e) {}
                  });
                } catch (e) {}
                return originalSend.apply(this, arguments);
              };
            }
          } catch (e) {}
          function scanVideos() {
            if (!downloadsEnabled()) return;
            try {
              var videos = document.querySelectorAll("video");
              var bestFile = null;
              var bestScore = -1;
              for (var i = 0; i < videos.length; i++) {
                var v = videos[i];
                if (v.muted && v.loop) continue; // previews and ads
                var urls = [v.currentSrc, v.src];
                var sources = v.querySelectorAll("source[src]");
                for (var j = 0; j < sources.length; j++) urls.push(sources[j].getAttribute("src"));
                for (var k = 0; k < urls.length; k++) {
                  var resolved = httpURL(urls[k]);
                  if (!resolved) continue;
                  var format = formatFromURL(resolved);
                  if (format) { report(resolved, format, "unknown"); continue; }
                  // A plain URL: an MP4 or an extensionless playlist. The app checks which before saving.
                  var playing = !v.paused && !v.ended;
                  var duration = isFinite(v.duration) ? v.duration : 0;
                  var score = (playing ? 1e9 : 0) + duration;
                  if (score > bestScore) { bestScore = score; bestFile = resolved; }
                }
              }
              if (bestFile) report(bestFile, "file", "unknown");
            } catch (e) {}
          }
          function scanPerformanceEntries(entries) {
            if (!entries || !entries.length) return;
            for (var i = 0; i < entries.length; i++) {
              var entry = entries[i];
              if (!entry || !entry.name) continue;
              var format = formatFromURL(entry.name);
              if (format) report(entry.name, format, "unknown");
            }
          }
          try {
            if (window.performance && typeof window.performance.getEntriesByType === "function") {
              scanPerformanceEntries(window.performance.getEntriesByType("resource"));
            }
          } catch (e) {}
          try {
            if (typeof PerformanceObserver === "function") {
              var observer = new PerformanceObserver(function (list) {
                try { scanPerformanceEntries(list.getEntries()); } catch (e) {}
              });
              try { observer.observe({ type: "resource", buffered: true }); }
              catch (e) { try { observer.observe({ entryTypes: ["resource"] }); } catch (e2) {} }
            }
          } catch (e) {}
          document.addEventListener("loadedmetadata", scanVideos, true);
          document.addEventListener("play", scanVideos, true);
          setInterval(scanVideos, 1500);
          scanVideos();
        })();
    """.trimIndent()
}
