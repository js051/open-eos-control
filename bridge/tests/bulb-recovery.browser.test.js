"use strict";

const assert = require("node:assert/strict");
const { spawn } = require("node:child_process");
const fs = require("node:fs");
const net = require("node:net");
const path = require("node:path");
const { chromium } = require("playwright");

const root = path.resolve(__dirname, "..");

async function freePort() {
  return new Promise((resolve, reject) => {
    const server = net.createServer();
    server.on("error", reject);
    server.listen(0, "127.0.0.1", () => {
      const { port } = server.address();
      server.close(() => resolve(port));
    });
  });
}

async function assertActionable(page, selector) {
  await page.locator(selector).scrollIntoViewIfNeeded();
  const geometry = await page.evaluate((target) => {
    const button = document.querySelector(target);
    const box = button.getBoundingClientRect();
    const points = [[0.5, 0.5], [0.25, 0.5], [0.75, 0.5], [0.5, 0.25], [0.5, 0.75]];
    return {
      visible: box.width > 0 && box.height > 0 && box.left >= 0 && box.top >= 0 &&
        box.right <= innerWidth && box.bottom <= innerHeight,
      enabled: !button.disabled,
      unobstructed: points.every(([x, y]) => button.contains(document.elementFromPoint(
        box.left + box.width * x, box.top + box.height * y,
      ))),
    };
  }, selector);
  if (!geometry.visible || !geometry.enabled || !geometry.unobstructed) {
    // Preserve the original failing snapshot; diagnostics do not retry the action.
    await page.screenshot({ path: path.join(root, "test-results", "bulb-actionability-failure.png"), fullPage: true })
      .catch(() => {});
    const details = await page.evaluate((target) => {
      const rect = element => {
        const box = element?.getBoundingClientRect();
        return box ? [box.x, box.y, box.width, box.height] : null;
      };
      const button = document.querySelector(target);
      const box = button.getBoundingClientRect();
      const points = [[0.5, 0.5], [0.25, 0.5], [0.75, 0.5], [0.5, 0.25], [0.5, 0.75]];
      const blockers = points.map(([x, y]) => {
        const hit = document.elementFromPoint(box.left + box.width * x, box.top + box.height * y);
        if (button.contains(hit)) return "target";
        if (!hit) return "none";
        return ["toast", "shutter-button", "exposure-strip", "latest-media-button"].find(id =>
          document.getElementById(id)?.contains(hit)) || "other";
      });
      return { target: rect(button), toast: rect(document.getElementById("toast")),
        viewport: [innerWidth, innerHeight], blockers };
    }, selector).catch(() => ({ unavailable: true }));
    console.log("OEC_BULB_ACTIONABILITY", JSON.stringify(details));
  }
  assert.deepEqual(geometry, { visible: true, enabled: true, unobstructed: true }, `${selector} must remain reachable`);
}

async function assertWarningDoesNotOverlapControls(page) {
  const result = await page.evaluate(() => {
    const warning = document.querySelector("#shutter-disconnect-warning");
    const box = warning.getBoundingClientRect();
    const overlap = (selector) => {
      const control = document.querySelector(selector).getBoundingClientRect();
      return Math.min(box.right, control.right) > Math.max(box.left, control.left) &&
        Math.min(box.bottom, control.bottom) > Math.max(box.top, control.top);
    };
    return { normalFlow: getComputedStyle(warning).position === "static",
      shutter: overlap("#shutter-button"), exposure: overlap("#exposure-strip") };
  });
  assert.deepEqual(result, { normalFlow: true, shutter: false, exposure: false });
}

async function assertInformationalToastHitTesting(browser) {
  const html = fs.readFileSync(path.join(root, "open_eos_bridge", "static", "index.html"), "utf8");
  const toastMarkup = html.match(/<div id="toast"[^>]*><\/div>/)?.[0];
  const retryMarkup = html.match(/<button id="latest-media-retry"[^>]*>[^<]*<\/button>/)?.[0];
  assert.ok(toastMarkup && retryMarkup, "Use the production status and retry elements");
  const page = await browser.newPage({ viewport: { width: 1280, height: 900 }, locale: "en-US" });
  try {
    await page.setContent(`${retryMarkup}${toastMarkup}`);
    await page.addStyleTag({ path: path.join(root, "open_eos_bridge", "static", "styles.css") });
    const geometry = await page.evaluate(() => {
      const retry = document.querySelector("#latest-media-retry");
      const toast = document.querySelector("#toast");
      // Freeze the exact observed failure geometry, not a new product layout.
      Object.assign(retry.style, { position: "fixed", left: "967px", top: "774.96875px",
        width: "297px", height: "48px" });
      Object.assign(toast.style, { width: "420px", height: "74px" });
      retry.hidden = false;
      toast.hidden = false;
      toast.classList.add("error");
      toast.textContent = "Synthetic capture status readback warning";
      window.syntheticReadOnlyClicks = 0;
      retry.addEventListener("click", () => { window.syntheticReadOnlyClicks += 1; });
      const rect = element => {
        const box = element.getBoundingClientRect();
        return [box.x, box.y, box.width, box.height];
      };
      return { target: rect(retry), toast: rect(toast) };
    });
    assert.deepEqual(geometry, { target: [967, 774.96875, 297, 48], toast: [840, 806, 420, 74] });
    assert.equal(await page.getAttribute("#toast", "role"), "status");
    assert.equal(await page.getAttribute("#toast", "aria-live"), "polite");
    assert.equal(await page.locator("#toast button, #toast a, #toast [tabindex]").count(), 0);
    assert.equal(await page.isVisible("#toast"), true);
    // Keep the original five-point helper, including the point covered by the visible toast.
    await assertActionable(page, "#latest-media-retry");
    await page.mouse.click(967 + 297 * 0.5, 774.96875 + 48 * 0.75);
    assert.equal(await page.evaluate(() => window.syntheticReadOnlyClicks), 1);
    assert.equal(await page.isVisible("#toast"), true);
    assert.equal(await page.textContent("#toast"), "Synthetic capture status readback warning");
    console.log("PASS: visible informational toast preserves five-point retry hit testing and read-only click");
  } finally {
    await page.close();
  }
}

// As in the ISO receipt test, observe the native response before Chromium can
// discard its CDP copy. Never fetch a second time, especially for REC writes.
async function observeRecordingJson(page, method, suffix) {
  await page.evaluate(({ method, suffix }) => {
    const original = window.fetch;
    window.__recordingReceipt = null;
    window.fetch = function (input, init) {
      const url = new URL(input instanceof Request ? input.url : String(input), location.href);
      const verb = init?.method || (input instanceof Request ? input.method : "GET");
      const sent = original.call(this, input, init);
      if (url.origin === location.origin && verb === method &&
          /^\/v1\/session\/[^/]+(\/.+)$/.exec(url.pathname)?.[1] === suffix) {
        window.fetch = original;
        sent.then(async response => {
          const body = await response.clone().json();
          window.__recordingReceipt = { url: response.url, status: response.status, body };
        }).catch(() => { window.__recordingReceipt = { failed: true }; });
      }
      return sent;
    };
  }, { method, suffix });
  return async response => {
    assert.equal(response.request().method(), method);
    await page.waitForFunction(() => window.__recordingReceipt !== null);
    return page.evaluate(({ url, status }) => {
      const receipt = window.__recordingReceipt;
      delete window.__recordingReceipt;
      if (!receipt || receipt.failed || receipt.url !== url || receipt.status !== status) {
        throw new Error("Missing or mismatched native recording response");
      }
      return receipt.body;
    }, { url: response.url(), status: response.status() });
  };
}

async function run() {
  const port = await freePort();
  const origin = `http://127.0.0.1:${port}`;
  const server = spawn(process.env.PYTHON || (process.platform === "win32" ? "python" : "python3"), [
    "-m", "uvicorn", "tests.bulb_browser_server:app", "--host", "127.0.0.1",
    "--port", String(port), "--log-level", "warning",
  ], { cwd: root, stdio: ["ignore", "pipe", "pipe"] });
  let stderr = "";
  server.stderr.on("data", (chunk) => { stderr += chunk; });
  let browser;
  try {
    let peer;
    for (let attempt = 0; attempt < 100; attempt += 1) {
      try {
        peer = await (await fetch(`${origin}/__test/peer`)).json();
        break;
      } catch (_) {
        if (server.exitCode !== null) throw new Error(stderr);
        await new Promise((resolve) => setTimeout(resolve, 100));
      }
    }
    assert.ok(peer, `Bridge did not start: ${stderr}`);
    const configure = async (json) => {
      const response = await fetch(`${peer.origin}/__test/config`, {
        method: "PUT", headers: { "Content-Type": "application/json" }, body: JSON.stringify(json),
      });
      assert.equal(response.status, 200);
    };
    const cameraState = async () => (await fetch(`${peer.origin}/__test/state`)).json();
    browser = await chromium.launch({
      headless: true,
      ...(process.env.CHROMIUM_PATH ? { executablePath: process.env.CHROMIUM_PATH } : {}),
    });
    fs.mkdirSync(path.join(root, "test-results"), { recursive: true });
    await assertInformationalToastHitTesting(browser);
    const page = await browser.newPage({ viewport: { width: 1280, height: 900 }, locale: "en-US" });
    // Status refresh updates the server's settings cache. A second settled refresh avoids
    // depending on the unrelated pre-existing parallel status/capability cache ordering.
    const refreshMode = async () => {
      for (let attempt = 0; attempt < 2; attempt += 1) {
        await page.click("#refresh-button");
        await page.waitForFunction(() => document.querySelector("#operation-state")?.textContent === "Ready");
      }
    };
    const pageErrors = [];
    page.on("pageerror", (error) => pageErrors.push(error.message));
    // Diagnostics only: retain the original request identity and never retry a mutation.
    const recordingTerminals = new WeakMap();
    const pageLifecycle = { mainFrameNavigations: 0, closed: false, crashed: false };
    const isRecordingStart = request => request.method() === "POST" &&
      request.url().endsWith("/recording/start/outcome");
    page.on("requestfinished", request => {
      if (isRecordingStart(request)) recordingTerminals.set(request, { terminal: "finished" });
    });
    page.on("requestfailed", request => {
      if (!isRecordingStart(request)) return;
      const reason = request.failure()?.errorText;
      const allowed = ["net::ERR_ABORTED", "net::ERR_FAILED", "net::ERR_CONNECTION_RESET"];
      recordingTerminals.set(request, { terminal: "failed", reason: allowed.includes(reason) ? reason : "other" });
    });
    page.on("framenavigated", frame => {
      if (frame === page.mainFrame()) pageLifecycle.mainFrameNavigations += 1;
    });
    page.on("close", () => { pageLifecycle.closed = true; });
    page.on("crash", () => { pageLifecycle.crashed = true; });
    let withdrawBulbCapability = false;
    await page.route(/\/capabilities$/, async (route) => {
      const response = await route.fetch();
      const json = await response.json();
      if (withdrawBulbCapability) json.supported = json.supported.filter((value) => value !== "BULB_EXPOSURE");
      await route.fulfill({ response, json });
    });
    const requests = [];
    page.on("request", (request) => {
      if (/\/bulb\/(start|stop)(?:\/owned)?$/.test(request.url())) requests.push(request.url());
    });
    await page.goto(origin);
    await page.click("#ccapi-mode-button");
    await page.fill("#ccapi-url-input", peer.origin);
    await page.click("#connect-button");
    await page.waitForSelector("#control-view:not([hidden])");
    await page.waitForFunction(() => document.querySelector("#shutter-button")?.getAttribute("aria-label") === "Start Bulb exposure");

    // Hold Start before it reaches Bridge. Stop must create a tombstone first,
    // and this delayed Start may never dispatch a camera press afterward.
    const ownedStartRoute = /\/bulb\/start\/owned$/;
    let releaseStart;
    let observeHeldStart;
    const startGate = new Promise(resolve => { releaseStart = resolve; });
    const heldStart = new Promise(resolve => { observeHeldStart = resolve; });
    const holdStart = async route => { observeHeldStart(); await startGate; await route.continue(); };
    await page.route(ownedStartRoute, holdStart);
    await page.click("#shutter-button");
    await heldStart;
    assert.equal(await page.getAttribute("#shutter-button", "aria-label"), "Stop Bulb exposure");
    assert.equal(await page.textContent("#operation-state"), "Bulb start is pending. Stop is available.");
    await assertActionable(page, "#shutter-button");
    await assertActionable(page, "#disconnect-button");
    assert.equal(await page.isDisabled("#autofocus-button"), true);
    assert.equal(await page.isDisabled("#photo-mode-button"), true);
    await page.click("#shutter-button");
    await page.waitForFunction(() => document.querySelector("#operation-state")?.textContent ===
      "This Bulb request was cancelled before it started.");
    assert.equal((await cameraState()).commands.length, 0);
    const lateStart = page.waitForResponse(response => ownedStartRoute.test(response.url()));
    releaseStart();
    const cancelledStart = await lateStart;
    assert.notEqual((await cancelledStart.json()).outcome, "started");
    await page.unroute(ownedStartRoute, holdStart);
    assert.equal((await cameraState()).commands.length, 0);
    const priorOwnedStarts = requests.filter(url => url.endsWith("/bulb/start/owned")).length;
    const priorOwnedStops = requests.filter(url => url.endsWith("/bulb/stop/owned")).length;

    // The camera receives full_press; both the reply and compensating release fail.
    await page.click("#shutter-button");
    await page.waitForFunction(() => document.querySelector("#shutter-button")?.getAttribute("aria-label") === "Retry camera stop");
    assert.equal(await page.isDisabled("#shutter-button"), false);
    assert.equal(await page.isDisabled("#photo-mode-button"), true);
    assert.equal(await page.isDisabled("#video-mode-button"), true);
    assert.equal(await page.isDisabled("#half-press-button"), true);
    assert.equal(await page.isDisabled("#live-toggle-button"), true);
    assert.equal(await page.isDisabled("#rail-live-button"), true);
    assert.equal(await page.isVisible("#toast"), false);
    assert.match(await page.textContent("#bulb-indicator"), /stop unconfirmed/i);
    assert.equal((await cameraState()).commands.length, 2);

    // Neither a changed mode nor a failed status refresh may turn Stop into Start.
    await configure({ mode: "Manual", drop_status: true });
    await page.click("#refresh-button");
    await page.waitForFunction(() => document.querySelector("#operation-state")?.classList.contains("error-text"));
    assert.equal(await page.getAttribute("#shutter-button", "aria-label"), "Retry camera stop");
    await configure({ drop_status: false });
    await refreshMode();
    assert.equal(await page.getAttribute("#shutter-button", "aria-label"), "Retry camera stop");

    const firstRetryResponse = page.waitForResponse(response => response.url().endsWith("/bulb/stop/owned"));
    await page.click("#shutter-button");
    assert.equal((await firstRetryResponse).status(), 502);
    await page.waitForFunction(() => !document.querySelector("#bulb-indicator")?.textContent.includes("Waiting for"));
    assert.equal(await page.getAttribute("#shutter-button", "aria-label"), "Retry camera stop");
    assert.equal((await cameraState()).commands.length, 3);
    const results = path.join(root, "test-results");
    fs.mkdirSync(results, { recursive: true });
    await page.screenshot({ path: path.join(results, "bulb-release-unconfirmed.png"), fullPage: true });
    await page.setViewportSize({ width: 390, height: 844 });
    await assertActionable(page, "#shutter-button");
    assert.equal(await page.isDisabled("#live-toggle-button"), true);
    assert.equal(await page.isDisabled("#rail-live-button"), true);
    assert.equal(await page.isVisible("#toast"), false);
    // A real narrow-viewport retry must remain clickable immediately after the next failure.
    const narrowRetryResponse = page.waitForResponse(response => response.url().endsWith("/bulb/stop/owned"));
    await page.click("#shutter-button");
    assert.equal((await narrowRetryResponse).status(), 502);
    await page.waitForFunction(() => !document.querySelector("#bulb-indicator")?.textContent.includes("Waiting for"));
    assert.equal((await cameraState()).commands.length, 4);
    await assertActionable(page, "#shutter-button");
    assert.equal(await page.isVisible("#toast"), false);
    await page.screenshot({ path: path.join(results, "bulb-release-unconfirmed-mobile.png"), fullPage: true });

    await configure({ reject_release: false });
    await page.click("#shutter-button");
    await page.waitForFunction(() => {
      const toast = document.querySelector("#toast");
      return toast && !toast.hidden && toast.textContent === "Camera stop confirmed";
    });
    assert.equal(await page.isVisible("#bulb-indicator"), false);
    assert.equal(await page.isDisabled("#photo-mode-button"), false);
    assert.equal((await cameraState()).active, false);
    assert.equal(requests.filter((url) => url.endsWith("/bulb/start/owned")).length - priorOwnedStarts, 1);
    assert.equal(requests.filter((url) => url.endsWith("/bulb/stop/owned")).length - priorOwnedStops, 3);
    assert.equal((await cameraState()).commands.filter(([, , body]) => body.action === "full_press").length, 1);

    await page.setViewportSize({ width: 1280, height: 900 });
    // An acknowledged exposure keeps Stop when the body switches away from Bulb.
    await configure({ mode: "Bulb", drop_press: false, reject_release: false });
    await refreshMode();
    await page.waitForFunction(() => document.querySelector("#shutter-button")?.getAttribute("aria-label") === "Start Bulb exposure");
    await page.click("#shutter-button");
    await page.waitForFunction(() => document.querySelector("#operation-state")?.textContent === "Bulb exposure started");
    assert.equal(await page.isVisible("#toast"), false);
    await page.setViewportSize({ width: 390, height: 844 });
    await assertActionable(page, "#shutter-button");
    assert.equal(await page.isVisible("#toast"), false);
    await page.setViewportSize({ width: 1280, height: 900 });
    withdrawBulbCapability = true;
    await configure({ mode: "Manual", status_failure_after_release: true });
    await refreshMode();
    assert.equal(await page.getAttribute("#shutter-button", "aria-label"), "Stop Bulb exposure");
    assert.equal(await page.isDisabled("#shutter-button"), false);
    const beforeStop = (await cameraState()).commands.length;
    // A previous successful Stop leaves the same text in the now-hidden toast. Wait for
    // this operation to publish a visible confirmation, not that stale DOM text.
    assert.equal(await page.isVisible("#toast"), false);
    const stopResponse = page.waitForResponse((response) => response.url().endsWith("/bulb/stop/owned"));
    await page.click("#shutter-button");
    assert.equal((await stopResponse).status(), 502);
    await page.waitForFunction(() => document.querySelector("#shutter-button")?.getAttribute("aria-label") === "Retry camera stop");
    // A later ordinary idle status cannot settle the saved owner's Stop duty.
    await configure({ status_failure_after_release: false });
    await refreshMode();
    assert.equal(await page.getAttribute("#shutter-button", "aria-label"), "Retry camera stop");
    assert.equal(await page.isVisible("#toast"), false);
    await page.click("#shutter-button");
    await page.waitForFunction(() => {
      const toast = document.querySelector("#toast");
      return toast && !toast.hidden && toast.textContent === "Camera stop confirmed";
    });
    assert.equal(await page.isVisible("#bulb-indicator"), false);
    assert.equal(await page.isDisabled("#photo-mode-button"), false);
    assert.equal((await cameraState()).commands.length, beforeStop + 1, "Retry reads the saved released provider state without another physical release");
    assert.equal((await cameraState()).active, false);
    withdrawBulbCapability = false;
    await configure({ status_failure_after_release: false });

    // Teardown reports the unresolved release and does not carry stop responsibility to a new session.
    await configure({ mode: "Bulb", drop_press: true, reject_release: true });
    await refreshMode();
    await page.waitForFunction(() => document.querySelector("#shutter-button")?.getAttribute("aria-label") === "Start Bulb exposure");
    await page.click("#shutter-button");
    await page.waitForFunction(() => document.querySelector("#shutter-button")?.getAttribute("aria-label") === "Retry camera stop");
    await page.click("#disconnect-button");
    await page.waitForSelector("#connection-view:not([hidden])");
    assert.equal(await page.textContent("#connection-error"), "Connection closed locally; the camera stop is unconfirmed. Check the camera before reconnecting.");
    assert.notEqual(await page.textContent("#toast"), "Camera disconnected");
    const beforeReconnect = (await cameraState()).commands.length;
    await page.click("#connect-button");
    await page.waitForSelector("#control-view:not([hidden])");
    assert.equal(await page.getAttribute("#shutter-button", "aria-label"), "Start Bulb exposure");
    assert.equal((await cameraState()).commands.length, beforeReconnect);
    assert.equal(await page.isVisible("#shutter-disconnect-warning"), true);
    assert.match(await page.textContent("#shutter-disconnect-warning"), /previous connection/);
    // A new exposure is explicitly requested; the old warning must never obstruct its Stop.
    await configure({ drop_press: false, reject_release: false });
    await page.click("#shutter-button");
    await page.waitForFunction(() => document.querySelector("#operation-state")?.textContent === "Bulb exposure started");
    assert.equal((await cameraState()).commands.length, beforeReconnect + 1);
    assert.equal(await page.isVisible("#toast"), false);
    await assertActionable(page, "#shutter-button");
    await assertActionable(page, "#shutter-disconnect-confirm");
    await assertWarningDoesNotOverlapControls(page);
    await page.screenshot({ path: path.join(results, "bulb-previous-session-warning.png"), fullPage: true });
    await page.setViewportSize({ width: 390, height: 844 });
    await assertActionable(page, "#shutter-button");
    await assertActionable(page, "#shutter-disconnect-confirm");
    await assertWarningDoesNotOverlapControls(page);
    await page.screenshot({ path: path.join(results, "bulb-previous-session-warning-mobile.png"), fullPage: true });
    await page.click("#shutter-disconnect-confirm");
    assert.equal(await page.isVisible("#shutter-disconnect-warning"), false);
    assert.equal((await cameraState()).commands.length, beforeReconnect + 1);
    await assertActionable(page, "#shutter-button");
    await page.click("#shutter-button");
    await page.waitForFunction(() => document.querySelector("#shutter-button")?.getAttribute("aria-label") === "Start Bulb exposure");
    assert.equal((await cameraState()).commands.length, beforeReconnect + 2);
    await page.click("#disconnect-button");
    await page.waitForSelector("#connection-view:not([hidden])");
    assert.equal((await cameraState()).commands.length, beforeReconnect + 2);

    // Short controls own the same reachable stop-only recovery even outside Bulb mode.
    await page.setViewportSize({ width: 1280, height: 900 });
    await configure({ mode: "Manual", drop_press: false, reject_release: true,
      direct_shutter: false, dedicated_af: true, media_enabled: true, media_ready: false, capture_count: 0 });
    await page.click("#connect-button");
    await page.waitForSelector("#control-view:not([hidden])");
    await page.waitForFunction(() => document.querySelector("#latest-media-label")?.textContent === "SYNTHETIC_OLD.JPG");
    for (const [selector, startAction, stopAction] of [
      ["#shutter-button", "full_press", "release"],
      ["#half-press-button", "half_press", "release"],
      ["#autofocus-button", "start", "stop"],
    ]) {
      await configure({ reject_release: true });
      const before = (await cameraState()).commands.length;
      await page.click(selector);
      await page.waitForFunction(() => document.querySelector("#shutter-button")?.getAttribute("aria-label") === "Retry camera stop");
      assert.match(await page.textContent("#bulb-indicator"), /shutter or autofocus may still be active/i);
      assert.doesNotMatch(await page.textContent("#bulb-indicator"), /Bulb/);
      assert.equal(await page.isDisabled("#half-press-button"), true);
      assert.equal(await page.isDisabled("#autofocus-button"), true);
      await page.setViewportSize({ width: 390, height: 844 });
      await assertActionable(page, "#shutter-button");
      if (startAction === "start") {
        await page.locator("#control-view .language-select").selectOption("zh-TW");
        assert.equal(await page.getAttribute("#shutter-button", "aria-label"), "重試停止相機操作");
        assert.match(await page.textContent("#bulb-indicator"), /快門或自動對焦可能仍在作用/);
        assert.doesNotMatch(await page.textContent("#bulb-indicator"), /Bulb|長曝光/);
        await assertActionable(page, "#shutter-button");
        await page.screenshot({ path: path.join(results, "bridge-short-control-stop-zh-TW.png"), fullPage: true });
        await page.locator("#control-view .language-select").selectOption("en");
      }
      await configure({ reject_release: false });
      await page.click("#shutter-button");
      await page.waitForFunction(() => !document.querySelector("#bulb-indicator") || document.querySelector("#bulb-indicator").hidden);
      assert.deepEqual((await cameraState()).commands.slice(before).map(([, , body]) => body.action),
        [startAction, stopAction, stopAction], "Retry sends only the original control's stop");
      await page.setViewportSize({ width: 1280, height: 900 });
    }

    // The real shutter and release ACK, then the TCP status read is lost. The page
    // preserves the warning while its existing read-only JPEG journey stays usable.
    await page.uncheck("#shutter-af-toggle");
    await configure({ status_failure_after_release: true, media_ready: false });
    const beforeCapture = (await cameraState()).commands.length;
    const reviewRequests = [];
    page.on("request", (request) => {
      if (/\/media\?limit=8$/.test(request.url())) reviewRequests.push(request.url());
    });
    const capturedResponse = page.waitForResponse((response) => response.url().endsWith("/capture/still"));
    await page.click("#shutter-button");
    const captured = await capturedResponse;
    assert.equal(captured.status(), 502);
    assert.equal((await captured.json()).error.code, "CAPTURE_STATUS_READBACK_FAILED");
    await page.getByRole("button", { name: /check again/i }).waitFor({ state: "visible" });
    // The retry is already visible but disabled during the automatic bounded search.
    // Keep the peer unready until that search ends, so only this manual click finds NEW.
    await page.waitForFunction(() => {
      const button = document.querySelector("#latest-media-retry");
      return button && !button.hidden && !button.disabled;
    });
    await assertActionable(page, "#latest-media-retry");
    assert.equal(reviewRequests.length, 4, "The automatic search exhausts its four bounded reads");
    assert.equal(await page.locator("#latest-media-label").innerText(), "SYNTHETIC_OLD.JPG");
    await configure({ media_ready: true });
    await page.getByRole("button", { name: /check again/i }).click();
    await page.waitForFunction(() => document.querySelector("#latest-media-label")?.textContent === "SYNTHETIC_NEW.JPG");
    assert.equal(reviewRequests.length, 5, "The enabled manual retry performs one new read");
    await page.click("#latest-media-button");
    await page.waitForFunction(() => {
      const image = document.querySelector("#media-preview-image");
      return document.querySelector("#media-preview-dialog")?.open && image?.complete && image.naturalWidth === 32;
    });
    assert.deepEqual((await cameraState()).commands.slice(beforeCapture), [
      ["PUT", "/ccapi/ver100/shooting/control/shutterbutton/manual", { af: false, action: "full_press" }],
      ["PUT", "/ccapi/ver100/shooting/control/shutterbutton/manual", { af: false, action: "release" }],
    ], "Read-only review retry and JPEG preview never resend the shutter");
    await page.screenshot({ path: path.join(results, "bridge-capture-readback-jpeg-recovery.png"), fullPage: true });
    await page.click("#media-preview-close");
    await page.click("#disconnect-button");
    await page.waitForSelector("#connection-view:not([hidden])");
    for (const language of ["en", "zh-TW"]) {
      await configure({ mode: "Manual", drop_status: false, status_failure_after_release: false,
        media_enabled: false, reject_release: false, drop_press: false });
      await page.click("#connect-button");
      await page.waitForSelector("#control-view:not([hidden])");
      await page.locator("#control-view .language-select").selectOption(language);
      await page.click("#video-mode-button");
      const stopUnknown = language === "en" ? "Stop recording (status unconfirmed)" : "停止錄影（狀態未確認）";
      const recordLabel = language === "en" ? "Record" : "開始錄影";
      const responseOnly = language === "en"
        ? "Recording response received; current camera state unavailable. No video was selected."
        : "已收到錄影命令回應，目前相機狀態未知，未自動挑選影片。";
      const beforeRecording = (await cameraState()).commands.length;
      await configure({ drop_status: true });
      // This Canon-shaped peer does not implement a verified fresh recording
      // reader. A command receipt remains useful even when legacy status fails.
      const navigationCountBeforeStart = pageLifecycle.mainFrameNavigations;
      const readStart = await observeRecordingJson(page, "POST", "/recording/start/outcome");
      const startResponse = page.waitForResponse(response => response.url().endsWith("/recording/start/outcome"));
      await page.click("#shutter-button");
      const startResult = await startResponse;
      assert.equal(startResult.status(), 200);
      let startOutcome;
      try {
        startOutcome = await readStart(startResult);
      } catch (error) {
        // Only safe synthetic metadata; a diagnostic failure must not hide the original error.
        try {
          const request = startResult.request();
          const headers = startResult.headers();
          console.error("OEC_RECORDING_RESPONSE_DIAGNOSTIC", JSON.stringify({
            browserVersion: browser.version(), language, status: startResult.status(),
            method: request.method(), resourceType: request.resourceType(),
            redirected: request.redirectedFrom() !== null, serviceWorker: startResult.fromServiceWorker(),
            noStore: /(?:^|,)\s*no-store(?:,|$)/i.test(headers["cache-control"] || ""),
            contentLength: /^\d+$/.test(headers["content-length"] || "") ? Number(headers["content-length"]) : null,
            requestTerminal: recordingTerminals.get(request) || { terminal: "not-observed" },
            mainFrameNavigationsSinceStart: pageLifecycle.mainFrameNavigations - navigationCountBeforeStart,
            pageClosed: pageLifecycle.closed, pageCrashed: pageLifecycle.crashed,
            samePageOrigin: !page.isClosed() && page.url().startsWith(origin + "/"),
          }));
          // Optional observations must not stall or erase the core failure evidence.
          const bounded = async operation => {
            let timer;
            try {
              return await Promise.race([
                Promise.resolve().then(operation).catch(() => ({ unavailable: true })),
                new Promise(resolve => { timer = setTimeout(() => resolve({ timedOut: true }), 1000); }),
              ]);
            } finally { clearTimeout(timer); }
          };
          const [ui, camera] = await Promise.all([
            bounded(() => page.evaluate(label => ({
              stopRequiredLabel: document.querySelector("#shutter-button")?.getAttribute("aria-label") === label,
              shutterDisabled: document.querySelector("#shutter-button")?.disabled ?? null,
              recordIndicatorHidden: document.querySelector("#record-indicator")?.hidden ?? null,
            }), stopUnknown)),
            bounded(async () => {
              const snapshot = await fetch(`${peer.origin}/__test/state`, {
                signal: AbortSignal.timeout(1000),
              }).then(response => response.json());
              return {
                recording: typeof snapshot.recording === "boolean" ? snapshot.recording : null,
                commandActions: snapshot.commands.slice(beforeRecording, beforeRecording + 8).map(command =>
                  ["start", "stop"].includes(command[2]?.action) ? command[2].action : "other"),
              };
            }),
          ]);
          console.error("OEC_RECORDING_RESPONSE_DIAGNOSTIC_STATE", JSON.stringify({ ui, camera }));
        } catch (_) { console.error("OEC_RECORDING_RESPONSE_DIAGNOSTIC unavailable"); }
        throw error;
      }
      assert.equal(startOutcome.responseEvidence, "response-received");
      assert.equal(startOutcome.observation.observationEvidence, "unavailable");
      assert.equal(startOutcome.observation.recording, null);
      await page.waitForFunction(({ label, text }) =>
        document.querySelector("#shutter-button")?.getAttribute("aria-label") === label &&
        document.querySelector("#operation-state")?.textContent === text, { label: stopUnknown, text: responseOnly });
      await assertActionable(page, "#shutter-button");
      assert.equal(await page.isDisabled("#photo-mode-button"), true);
      assert.equal(await page.locator("#record-indicator").isHidden(), true);
      assert.deepEqual((await cameraState()).commands.slice(beforeRecording), [
        ["POST", "/ccapi/ver100/shooting/control/recbutton", {action:"start"}],
      ], "A Start receipt never causes automatic REC replay");
      const readStop = await observeRecordingJson(page, "POST", "/recording/stop/outcome");
      const stopResponse = page.waitForResponse(response => response.url().endsWith("/recording/stop/outcome"));
      await page.click("#shutter-button");
      const stopResult = await stopResponse;
      assert.equal(stopResult.status(), 200);
      const stopOutcome = await readStop(stopResult);
      assert.equal(stopOutcome.responseEvidence, "response-received");
      assert.equal(stopOutcome.observation.observationEvidence, "unavailable");
      assert.equal(stopOutcome.observation.recording, null);
      await page.waitForFunction(({label, text}) =>
        document.querySelector("#shutter-button")?.getAttribute("aria-label") === label &&
        !document.querySelector("#shutter-button").disabled &&
        document.querySelector("#operation-state")?.textContent === text, {label:recordLabel, text:responseOnly});
      assert.equal(await page.locator("#latest-media-retry").isHidden(), true,
        "A Stop receipt cannot authorize stopped-video review");
      await configure({ drop_status: false });
      const readObservation = await observeRecordingJson(page, "GET", "/recording/observation");
      const observed = page.waitForResponse(response => response.url().endsWith("/recording/observation"));
      await page.locator("#recording-lifecycle-history button").first().click();
      assert.equal((await readObservation(await observed)).observationEvidence, "unavailable");
      await page.click("#refresh-button");
      await page.waitForFunction(label => document.querySelector("#shutter-button")?.getAttribute("aria-label") === label,
        recordLabel);
      assert.deepEqual((await cameraState()).commands.slice(beforeRecording), [
        ["POST", "/ccapi/ver100/shooting/control/recbutton", {action:"start"}],
        ["POST", "/ccapi/ver100/shooting/control/recbutton", {action:"stop"}],
      ], "Read-only observation and cached-status refresh never replay REC");
      assert.equal(await page.locator("#record-indicator").isHidden(), true);
      await page.screenshot({path:path.join(results, `bridge-recording-response-only-${language}.png`)});
      for (const lostHop of ["camera", "bridge"]) {
        const beforeLost = (await cameraState()).commands.length;
        const routePattern = "**/v1/session/*/recording/start/outcome";
        if (lostHop === "camera") await configure({drop_recording_response:true});
        else await page.route(routePattern, async route => {
          const response = await route.fetch();
          assert.equal(response.status(), 200, "Bridge completed the command before its reply was lost");
          await route.abort("connectionreset");
        });
        await page.click("#shutter-button");
        await page.waitForFunction(label => document.querySelector("#shutter-button")?.getAttribute("aria-label") === label &&
          !document.querySelector("#shutter-button").disabled, stopUnknown);
        assert.equal((await cameraState()).recording, true, "Independent peer applied Start before losing the reply");
        assert.equal(await page.isDisabled("#photo-mode-button"), true);
        const readStatus = await observeRecordingJson(page, "GET", "/status");
        const statusRead = page.waitForResponse(response => response.url().endsWith("/status"));
        await page.click("#refresh-button");
        const statusResult = await statusRead;
        assert.equal((await readStatus(statusResult)).recording, lostHop === "bridge",
          "Camera-hop loss leaves the old false ACK cache; Bridge-hop loss has a true ACK cache");
        await page.waitForFunction(label => document.querySelector("#shutter-button")?.getAttribute("aria-label") === label &&
          !document.querySelector("#shutter-button").disabled, stopUnknown);
        assert.deepEqual((await cameraState()).commands.slice(beforeLost).map(command => command[2].action), ["start"],
          "Refresh cannot replay REC or clear unknown responsibility from an ACK cache");
        if (lostHop === "camera") await configure({drop_recording_response:false});
        else await page.unroute(routePattern);
        const stopAcknowledged = page.waitForResponse(response => response.url().endsWith("/recording/stop/outcome"));
        await page.click("#shutter-button");
        assert.equal((await stopAcknowledged).status(), 200);
        await page.waitForFunction(label => document.querySelector("#shutter-button")?.getAttribute("aria-label") === label,
          recordLabel);
        assert.equal((await cameraState()).recording, false);
        assert.deepEqual((await cameraState()).commands.slice(beforeLost).map(command => command[2].action), ["start", "stop"]);
        await page.screenshot({path:path.join(results, `bridge-recording-lost-${lostHop}-${language}.png`)});
        console.log(`PASS: applied REC with ${lostHop} response loss preserves deliberate Stop: ${language}`);
      }
      await page.click("#disconnect-button");
      await page.waitForSelector("#connection-view:not([hidden])");
      console.log(`PASS: recording receipts remain separate from unavailable fresh observation: ${language}`);
    }
    assert.deepEqual(pageErrors, []);
    console.log("PASS: real Bridge HTTP peer + browser Bulb/short-control stop-only recovery and acknowledged capture JPEG recovery");
  } finally {
    await browser?.close();
    server.kill();
    await Promise.race([
      new Promise((resolve) => server.once("exit", resolve)),
      new Promise((resolve) => setTimeout(resolve, 5000)),
    ]);
    if (server.exitCode === null) server.kill("SIGKILL");
  }
}

run().catch((error) => { console.error(error); process.exitCode = 1; });
