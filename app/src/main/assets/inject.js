// Injected into every Mainsail page at document start (see WebViewHolder). It:
// - pauses webcams while the app is in the background and restarts them on return,
// - reloads an embedded webcam player that shows no picture,
// - lets the app see whether Mainsail lost its Moonraker connection and reconnect it,
// - reports fullscreen elements (for picture-in-picture),
// - drops a text box's focus on taps elsewhere (stops the keyboard popping back up),
// - routes <a download href="blob:/data:"> saves to the native "Save as" picker.
(function () {
    if (window.__mainsailView) return;
    var mv = (window.__mainsailView = {});
    var live = [];
    var suspended = [];
    var isSuspended = false;

    var NativePC = window.RTCPeerConnection;
    if (NativePC) {
        var Wrapped = function (config, constraints) {
            var pc = new NativePC(config, constraints);
            if (isSuspended) {
                // Created while hidden (e.g. a pending restart timer fired): let it start,
                // then shut it down and revive it with the others on resume.
                setTimeout(function () {
                    if (isSuspended) suspend(pc);
                    else live.push(pc);
                }, 1000);
            } else {
                live.push(pc);
            }
            return pc;
        };
        Wrapped.prototype = NativePC.prototype;
        Object.setPrototypeOf(Wrapped, NativePC);
        window.RTCPeerConnection = Wrapped;
    }

    // Watch the page's own Moonraker websocket (without changing it) so the app can tell,
    // when it comes back to the foreground, whether Mainsail lost its connection. Only the
    // connection to the printer Mainsail is showing counts (the first one the page opens,
    // until Mainsail's client is pointed at another printer): its printer farm opens
    // /websocket connections to other printers too, and one of those being offline must not
    // count as this printer's connection being lost.
    var NativeWS = window.WebSocket;
    var mainSocketUrl = null;
    var mainSocket = null;
    var lastMessageAt = 0;
    // This script also runs in embedded frames (e.g. a webcam player); only the page
    // itself logs, relays and watches the printer connection.
    var isTop = window.top === window;

    function log(message) {
        if (!isTop) return;
        try {
            if (window.MainsailViewBridge) window.MainsailViewBridge.log(message);
        } catch (e) {}
    }

    // RelaySocket: a WebSocket look-alike whose connection is held by the app's own process
    // (RelaySockets.kt), which keeps answering the printer while the phone has this page
    // frozen and hands over everything that arrived once the page runs again.
    var relayBridge = isTop ? window.MainsailViewSocket : null;
    var relays = {};
    var relayCounter = 0;

    // Mainsail drops a connection that brings no message for 10 s. A relayed connection is
    // watched by the app itself, and its messages are held while the app is in the background,
    // so silence doesn't mean the printer is gone: hand Mainsail an empty message (which it
    // ignores) often enough to keep it from giving up on a healthy connection.
    var KEEP_ALIVE_MS = 4000;
    function keepAlive(ws) {
        ws._keepAlive = setInterval(function () {
            if (ws.readyState !== 1) clearInterval(ws._keepAlive);
            else if (typeof ws.onmessage === 'function') ws.onmessage(new MessageEvent('message', { data: '{"jsonrpc":"2.0"}' }));
        }, KEEP_ALIVE_MS);
    }

    function RelaySocket(url) {
        this.url = new URL(url, location.href).href;
        this.readyState = 0;
        this.protocol = '';
        this.extensions = '';
        this.binaryType = 'blob';
        this.bufferedAmount = 0;
        this.onopen = this.onmessage = this.onclose = this.onerror = null;
        this._listeners = {};
        this._id = ++relayCounter;
        relays[this._id] = this;
        relayBridge.postMessage(JSON.stringify({ t: 'open', id: this._id, url: this.url }));
    }
    ['CONNECTING', 'OPEN', 'CLOSING', 'CLOSED'].forEach(function (name, i) {
        RelaySocket[name] = i;
        RelaySocket.prototype[name] = i;
    });
    RelaySocket.prototype.send = function (data) {
        if (this.readyState === 0) throw new DOMException('Still in CONNECTING state.', 'InvalidStateError');
        if (this.readyState !== 1) return;
        relayBridge.postMessage(JSON.stringify({ t: 'send', id: this._id, data: String(data) }));
    };
    RelaySocket.prototype.close = function (code, reason) {
        if (this.readyState >= 2) return;
        this.readyState = 2;
        relayBridge.postMessage(JSON.stringify({ t: 'close', id: this._id, code: code || 1000, reason: reason || '' }));
    };
    RelaySocket.prototype.addEventListener = function (type, fn) {
        (this._listeners[type] = this._listeners[type] || []).push(fn);
    };
    RelaySocket.prototype.removeEventListener = function (type, fn) {
        var list = this._listeners[type] || [];
        var i = list.indexOf(fn);
        if (i >= 0) list.splice(i, 1);
    };
    RelaySocket.prototype.dispatchEvent = function (event) {
        var self = this;
        var handler = self['on' + event.type];
        if (typeof handler === 'function') handler.call(self, event);
        (self._listeners[event.type] || []).slice().forEach(function (fn) {
            if (typeof fn === 'function') fn.call(self, event);
            else if (fn && typeof fn.handleEvent === 'function') fn.handleEvent(event);
        });
        return true;
    };
    if (relayBridge) {
        relayBridge.onmessage = function (e) {
            var m;
            try {
                m = JSON.parse(e.data);
            } catch (err) {
                return;
            }
            var ws = relays[m.id];
            if (!ws) return;
            if (m.t === 'open') {
                ws.readyState = 1;
                keepAlive(ws);
                ws.dispatchEvent(new Event('open'));
            } else if (m.t === 'msg') {
                if (ws.readyState === 1) ws.dispatchEvent(new MessageEvent('message', { data: m.data }));
            } else if (m.t === 'batch') {
                // Messages held while the app was in the background: deliver them all within
                // this one task, so Mainsail applies them and redraws once, not per message.
                for (var i = 0; i < m.data.length && ws.readyState === 1; i++) {
                    ws.dispatchEvent(new MessageEvent('message', { data: m.data[i] }));
                }
            } else if (m.t === 'close') {
                delete relays[m.id];
                clearInterval(ws._keepAlive);
                var wasOpen = ws.readyState === 1 || ws.readyState === 2;
                ws.readyState = 3;
                if (!m.clean && !wasOpen) ws.dispatchEvent(new Event('error'));
                ws.dispatchEvent(new CloseEvent('close', { code: m.code, reason: m.reason, wasClean: !!m.clean }));
            }
        };
    }
    function ago(t) {
        return t ? Math.round((Date.now() - t) / 1000) + ' s ago' : 'never';
    }

    // Listens to (never alters) Mainsail's printer connection, for the log and recovery.
    function watchMainSocket(ws) {
        var openedAt = 0;
        ws.addEventListener('open', function () {
            openedAt = lastMessageAt = Date.now();
            var vm = mainsailVm();
            var version = vm && vm.$store && vm.$store.state && vm.$store.state.packageVersion;
            log('Connected to the printer' + (version ? ' (Mainsail ' + version + ')' : ''));
        });
        ws.addEventListener('message', function () {
            lastMessageAt = Date.now();
        });
        ws.addEventListener('close', function (e) {
            log('Printer connection closed (code ' + e.code + (e.reason ? ', ' + e.reason : '') +
                (e.wasClean ? ', clean' : '') + '), open for ' +
                (openedAt ? Math.round((Date.now() - openedAt) / 1000) + ' s' : '0 s') +
                ', last message ' + ago(lastMessageAt));
            if (ws === mainSocket) scheduleRecovery();
        });
        var nativeClose = ws.close;
        ws.close = function () {
            if (ws.readyState === NativeWS.OPEN) log('Mainsail closed its connection itself; last message ' + ago(lastMessageAt));
            return nativeClose.apply(ws, arguments);
        };
    }

    if (NativeWS) {
        var WrappedWS = function (url, protocols) {
            var isMoonraker = /\/websocket(\?|$)/.test(new URL(url, location.href).pathname + '?');
            var ws;
            if (isMoonraker && relayBridge && protocols === undefined) ws = new RelaySocket(url);
            else ws = protocols === undefined ? new NativeWS(url) : new NativeWS(url, protocols);
            if (isTop && isMoonraker) {
                var shownUrl = clientUrl();
                if (mainSocketUrl === null) {
                    mainSocketUrl = shownUrl || ws.url;
                    log(ws instanceof RelaySocket ? 'Printer connection is relayed through the app'
                        : 'Printer connection is NOT relayed (WebView too old?)');
                } else if (shownUrl && shownUrl !== mainSocketUrl) {
                    log('Mainsail switched to another printer');
                    mainSocketUrl = shownUrl;
                }
                if (ws.url === mainSocketUrl) {
                    mainSocket = ws;
                    watchMainSocket(ws);
                }
            }
            return ws;
        };
        WrappedWS.prototype = NativeWS.prototype;
        Object.setPrototypeOf(WrappedWS, NativeWS); // keeps WebSocket.OPEN etc.
        window.WebSocket = WrappedWS;
    }

    // True when Mainsail's latest connection to its printer is closed (it gave up).
    mv.connectionLost = function () {
        if (!mainSocket) return false;
        return mainSocket.readyState === NativeWS.CLOSING || mainSocket.readyState === NativeWS.CLOSED;
    };

    function mainsailVm() {
        var root = document.querySelector('[data-app]') || document.getElementById('app');
        var vm = root && root.__vue__;
        return vm && vm.$socket ? vm : null;
    }

    // The address Mainsail's own client connects to, or null if it isn't there (yet).
    function clientUrl() {
        var vm = mainsailVm();
        if (!vm) return null;
        var client = vm.$socket.socket || vm.$socket; // Mainsail 2.20 moved it one level down
        return typeof client.url === 'string' && client.url ? new URL(client.url, location.href).href : null;
    }

    // Does what Mainsail's own "Try again" button does (TheConnectingDialog.reconnect):
    // reconnects and reloads the printer data without reloading the page. Returns false
    // if this Mainsail doesn't look as expected, so the app can reload the page instead.
    mv.reconnect = function () {
        var vm = mainsailVm();
        if (!vm || typeof vm.$socket.connect !== 'function') return false;
        try {
            if (vm.$store) vm.$store.dispatch('socket/setData', { connectingFailed: false });
            vm.$socket.connect();
            return true;
        } catch (e) {
            return false;
        }
    };

    // After the connection closes, give Mainsail's own quick retries (about 5 s) a chance,
    // then press its Try again if it's still down. Keeps going while the page is alive.
    var recoveryTimer = null;
    function scheduleRecovery() {
        if (recoveryTimer) return;
        log('Will press Try again in 6 s if still disconnected');
        recoveryTimer = setTimeout(function check() {
            recoveryTimer = null;
            if (mainSocket && mainSocket.readyState === NativeWS.CONNECTING) {
                // Mainsail is mid-retry: look again later rather than interrupt it.
                recoveryTimer = setTimeout(check, 6000);
                return;
            }
            if (!mv.connectionLost()) {
                log('Reconnected by itself');
                return;
            }
            log('Still disconnected: pressing Try again');
            if (!mv.reconnect()) log('Try again is not available in this Mainsail');
        }, 6000);
    }

    // Notes when the page itself was paused (frozen or heavily throttled by the phone).
    var lastTick = Date.now();
    if (isTop) setInterval(function () {
        var now = Date.now();
        if (now - lastTick > 15000) {
            log('Page was paused for ' + Math.round((now - lastTick) / 1000) + ' s' + (forcedHidden ? ' (app in background)' : ''));
        }
        lastTick = now;
    }, 2000);

    function suspend(pc) {
        if (pc.signalingState === 'closed') return;
        try {
            pc.close();
        } catch (e) {}
        suspended.push(pc);
    }

    // MJPEG streams: Mainsail starts/stops them on visibilitychange. Report the page as hidden
    // ourselves while in the background, so they stop even if WebView doesn't say so, and
    // report a fresh hidden -> visible on return so they always restart instead of freezing.
    var forcedHidden = false;
    function setForcedHidden(on) {
        if (on) {
            Object.defineProperty(document, 'visibilityState', { configurable: true, get: function () { return 'hidden'; } });
            Object.defineProperty(document, 'hidden', { configurable: true, get: function () { return true; } });
        } else {
            delete document.visibilityState;
            delete document.hidden;
        }
        forcedHidden = on;
    }
    function fireVisibilityChange() {
        document.dispatchEvent(new Event('visibilitychange'));
    }

    // Webcams shown in an embedded player (Mainsail's "iframe" webcam type) can't be paused
    // from here, and their stream stalls for good once the page has been frozen. Empty the
    // frame while the app is in the background and load it fresh on return, which is what
    // leaving and re-opening the page does.
    function webcamFrames() {
        return document.querySelectorAll('iframe.webcamImage, .webcamBackground iframe');
    }
    function pauseWebcamFrames() {
        webcamFrames().forEach(function (f) {
            if (f.hasAttribute('data-mv-src')) return;
            f.setAttribute('data-mv-src', f.getAttribute('src') || '');
            f.setAttribute('src', 'about:blank');
        });
    }
    function resumeWebcamFrames() {
        document.querySelectorAll('iframe[data-mv-src]').forEach(function (f) {
            var src = f.getAttribute('data-mv-src');
            f.removeAttribute('data-mv-src');
            camFrameState.delete(f); // a fresh start: its first stall is reloaded right away
            if (src) f.setAttribute('src', src);
        });
    }

    // Embedded players may connect only once and never retry (camera-streamer's /webrtc
    // page does exactly that): if that one try fails, e.g. because the phone's network is
    // still waking up on return, or the stream is dropped later, the picture stays empty
    // for good. Inside such a frame (this script runs there too), watch its videos; after
    // CAM_STALL_MS without a picture, ask the page to reload that frame. The page reloads
    // it at once the first time, then waits CAM_RETRY_GAPS_MS between tries.
    var CAM_STALL_MS = 8000;
    var CAM_RETRY_GAPS_MS = [10000, 20000, 40000, 60000];
    var CAM_LOGGED_TRIES = 5;
    var CAM_MESSAGE = '__mainsailViewCam';

    if (!isTop) {
        var noPictureSince = 0;
        var lastCamCheck = Date.now();
        var reportedPicture = false;
        var tellPage = function (state, ms) {
            try {
                var msg = { state: state, ms: ms || 0 };
                msg[CAM_MESSAGE] = true;
                window.parent.postMessage(msg, '*');
            } catch (e) {}
        };
        setInterval(function () {
            var now = Date.now();
            var paused = now - lastCamCheck > 5000; // the page was frozen: start counting afresh
            lastCamCheck = now;
            var videos = document.getElementsByTagName('video');
            if (paused || document.visibilityState === 'hidden' || videos.length === 0) {
                noPictureSince = 0;
                return;
            }
            var picture = false;
            for (var i = 0; i < videos.length; i++) {
                var v = videos[i];
                var t = v.currentTime;
                // Has a frame and is moving on, or was paused with a frame showing (by hand).
                if (v.readyState >= 2 && (v.paused || t !== v.__mvLastTime)) picture = true;
                v.__mvLastTime = t;
            }
            if (picture) {
                noPictureSince = 0;
                if (!reportedPicture) tellPage('picture');
                reportedPicture = true;
                return;
            }
            reportedPicture = false;
            if (!noPictureSince) noPictureSince = now;
            else if (now - noPictureSince >= CAM_STALL_MS) tellPage('stalled', now - noPictureSince);
        }, 2000);
    }

    // In the page: reload a webcam frame that reports no picture, with growing gaps.
    var camFrameState = new WeakMap();
    if (isTop) window.addEventListener('message', function (e) {
        var d = e.data;
        if (!d || d[CAM_MESSAGE] !== true) return;
        var frame = null;
        webcamFrames().forEach(function (f) {
            if (f.contentWindow === e.source) frame = f;
        });
        if (!frame) return;
        var s = camFrameState.get(frame);
        if (!s) camFrameState.set(frame, (s = { tries: 0, lastTryAt: 0 }));
        if (d.state === 'picture') {
            if (s.tries > 0) log('Webcam is showing a picture again (after ' + s.tries + (s.tries === 1 ? ' reload)' : ' reloads)'));
            s.tries = 0;
            return;
        }
        if (d.state !== 'stalled' || isSuspended || frame.hasAttribute('data-mv-src')) return;
        var now = Date.now();
        if (s.tries > 0 && now - s.lastTryAt < CAM_RETRY_GAPS_MS[Math.min(s.tries - 1, CAM_RETRY_GAPS_MS.length - 1)]) return;
        var src = frame.getAttribute('src');
        if (!src || src === 'about:blank') return;
        s.tries++;
        s.lastTryAt = now;
        if (s.tries <= CAM_LOGGED_TRIES) {
            log('Webcam had no picture for ' + Math.round(d.ms / 1000) + ' s: reloading it' +
                (s.tries > 1 ? ' (try ' + s.tries + ')' : '') +
                (s.tries === CAM_LOGGED_TRIES ? '; will keep trying every ' + CAM_RETRY_GAPS_MS[CAM_RETRY_GAPS_MS.length - 1] / 1000 + ' s without logging it' : ''));
        }
        frame.setAttribute('src', src); // setting src, even to the same address, loads it again
    });

    mv.suspendCams = function () {
        isSuspended = true;
        if (isTop) pauseWebcamFrames();
        var list = live;
        live = [];
        list.forEach(suspend);
        if (!forcedHidden) {
            setForcedHidden(true);
            fireVisibilityChange();
        }
    };

    // Mainsail's WebRTC streamers (camera-streamer, go2rtc, MediaMTX) restart themselves
    // when their connection reports "disconnected", so fake exactly that.
    mv.resumeCams = function () {
        if (isTop) resumeWebcamFrames();
        if (!forcedHidden) {
            setForcedHidden(true);
            fireVisibilityChange();
        }
        // Back to the real state: "visible" restarts the streams now; if WebView still says
        // "hidden", its own visibilitychange will start them a moment later.
        setForcedHidden(false);
        fireVisibilityChange();

        isSuspended = false;
        var list = suspended;
        suspended = [];
        list.forEach(function (pc) {
            try {
                Object.defineProperty(pc, 'connectionState', { configurable: true, get: function () { return 'disconnected'; } });
                Object.defineProperty(pc, 'iceConnectionState', { configurable: true, get: function () { return 'disconnected'; } });
                pc.dispatchEvent(new Event('iceconnectionstatechange'));
                pc.dispatchEvent(new Event('connectionstatechange'));
            } catch (e) {}
        });
    };

    // UI scale: Mainsail picks its layout (mobile/tablet/desktop/widescreen) from the page
    // width, so the app asks for a page of (screen width / scale) CSS px and zooms out to
    // fit it. Pinch-zoom then works on top, as on any page. width 0 = Mainsail's own.
    mv.applyScale = function (width) {
        if (!isTop) return;
        var content = width > 0 ? 'width=' + width : 'width=device-width,initial-scale=1.0';
        var metas = document.querySelectorAll('meta[name="viewport"]');
        var meta = metas[0];
        if (!meta) {
            if (!document.head) return;
            meta = document.createElement('meta');
            meta.name = 'viewport';
            document.head.appendChild(meta);
        }
        for (var i = 1; i < metas.length; i++) metas[i].remove();
        if (meta.content !== content) meta.content = content;
    };

    // Apply as soon as the page's own viewport tag is parsed, before Mainsail lays out; the
    // app applies it again once the page has loaded and whenever the width or scale changes.
    if (isTop) {
        var viewportWatcher = new MutationObserver(function () {
            if (!document.querySelector('meta[name="viewport"]')) return;
            viewportWatcher.disconnect();
            try {
                mv.applyScale(window.MainsailViewBridge ? window.MainsailViewBridge.pageWidth() : 0);
            } catch (e) {}
        });
        viewportWatcher.observe(document, { childList: true, subtree: true });
    }

    // Mainsail's temperature table: keep the heater power ("48 %") on one line. On narrow
    // layouts it wraps to "48 / %" whenever the value changes width, making the rows jump.
    if (isTop) {
        var layoutFix = document.createElement('style');
        layoutFix.textContent = '.temperature-panel-table td.state { white-space: nowrap; }';
        (document.head || document.documentElement).appendChild(layoutFix);
    }

    // Fullscreen (e.g. the webcam video's own fullscreen button): tell the app the shape of
    // what went fullscreen, so its picture-in-picture window matches.
    function reportFullscreen() {
        var bridge = window.MainsailViewBridge;
        var el = document.fullscreenElement || document.webkitFullscreenElement;
        if (!bridge || !el) return;
        var m = /^(VIDEO|CANVAS|IMG|IFRAME)$/.test(el.tagName) ? el : el.querySelector('video, canvas, img, iframe');
        var w = 0, h = 0;
        if (m) {
            w = m.videoWidth || m.naturalWidth || 0;
            h = m.videoHeight || m.naturalHeight || 0;
        }
        if (!(w > 0 && h > 0)) {
            w = 16;
            h = 9;
        }
        bridge.fullscreenState(true, w, h);
    }
    document.addEventListener('fullscreenchange', reportFullscreen);
    document.addEventListener('webkitfullscreenchange', reportFullscreen);

    // While something is fullscreen, keep "window resized" events from Mainsail. Entering
    // fullscreen (or rotating) resizes the page; Mainsail would then rearrange the dashboard
    // for the new size, rebuild the webcam panel, and that drops the webcam out of fullscreen.
    // One resize is sent when fullscreen ends so Mainsail catches up.
    var fullscreenEl = null;
    var widthBeforeFullscreen = 0;
    if (isTop) {
        // The resize arrives before the fullscreenchange event, so check the live state.
        window.addEventListener('resize', function (e) {
            if (document.fullscreenElement || document.webkitFullscreenElement) e.stopImmediatePropagation();
        }, true);
    }
    function onFullscreenChange() {
        if (!isTop) return;
        var el = document.fullscreenElement || document.webkitFullscreenElement;
        if (el) {
            fullscreenEl = el;
            widthBeforeFullscreen = window.innerWidth;
            log('Fullscreen started (' + el.tagName.toLowerCase() + ', page ' + window.innerWidth + ' px wide)');
        } else if (fullscreenEl) {
            log('Fullscreen ended (' + (fullscreenEl.isConnected ? 'webcam still on the page' : 'the page removed the webcam') +
                ', page width ' + widthBeforeFullscreen + ' -> ' + window.innerWidth + ' px)');
            fullscreenEl = null;
            window.dispatchEvent(new Event('resize'));
        }
    }
    document.addEventListener('fullscreenchange', onFullscreenChange);
    document.addEventListener('webkitfullscreenchange', onFullscreenChange);
    document.addEventListener('fullscreenerror', function () {
        log('The page could not go fullscreen');
    });

    mv.saveUrl = function (href, fileName) {
        fetch(href)
            .then(function (r) { return r.blob(); })
            .then(function (blob) {
                var reader = new FileReader();
                reader.onload = function () {
                    var s = reader.result;
                    window.MainsailViewBridge.saveBase64(s.substring(s.indexOf(',') + 1), blob.type || '', fileName || '');
                };
                reader.readAsDataURL(blob);
            })
            .catch(function (e) { console.error('MainsailView save failed', e); });
    };

    function intercept(a) {
        if (!window.MainsailViewBridge || !a || !a.hasAttribute || !a.hasAttribute('download')) return false;
        var href = a.href || '';
        if (href.indexOf('blob:') !== 0 && href.indexOf('data:') !== 0) return false;
        mv.saveUrl(href, a.getAttribute('download') || 'download');
        return true;
    }

    // Programmatic link.click(), including on links never added to the page.
    var nativeClick = HTMLAnchorElement.prototype.click;
    HTMLAnchorElement.prototype.click = function () {
        if (intercept(this)) return;
        return nativeClick.apply(this, arguments);
    };

    // WebView keeps the last text box (e.g. the console) focused when you tap elsewhere, so
    // every tap re-opens the keyboard and scrolls back to it. Drop that focus on taps that
    // land outside it.
    function isEditable(el) {
        if (!el || el.nodeType !== 1) return false;
        if (el.isContentEditable || el.tagName === 'TEXTAREA' || el.tagName === 'SELECT') return true;
        if (el.tagName !== 'INPUT') return false;
        var type = (el.type || '').toLowerCase();
        return ['button', 'checkbox', 'radio', 'range', 'color', 'file', 'submit', 'reset', 'image'].indexOf(type) < 0;
    }
    function blurOnOutsideTap(e) {
        var focused = document.activeElement;
        var target = e.target;
        if (!isEditable(focused) || isEditable(target)) return;
        // Taps on the field's own icons (e.g. Send) or its dropdown keep the focus.
        var field = focused.closest ? focused.closest('.v-input') : null;
        if (field && field.contains(target)) return;
        if (target && target.closest && target.closest('.v-menu__content')) return;
        focused.blur();
    }
    // All three: taps on e.g. a video's built-in controls don't always produce each one.
    ['touchstart', 'pointerdown', 'mousedown'].forEach(function (type) {
        document.addEventListener(type, blurOnOutsideTap, { capture: true, passive: true });
    });

    // Called by the app when the keyboard closes, so the next tap can't reopen it.
    mv.blurTextField = function () {
        if (isEditable(document.activeElement)) document.activeElement.blur();
    };

    // Real taps on download links.
    document.addEventListener('click', function (e) {
        var a = e.target && e.target.closest ? e.target.closest('a[download]') : null;
        if (a && intercept(a)) {
            e.preventDefault();
            e.stopPropagation();
        }
    }, true);
})();
