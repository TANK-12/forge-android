// Only the native start origin talks to the trusted computer; pairing links
// are delivered directly to Artemis and never enter page storage or history.
(() => {
  const byId = (id) => document.getElementById(id);
  const select = byId("stream-computer");
  let sequence = 0;
  let chosen = new URLSearchParams(location.search).get("play-host") || "";
  const previousAnswer = window.forgeAnswer;
  window.forgeAnswer = (result) => {
    if (result.stream_error) {
      byId("stream-error").textContent = result.stream_error;
      byId("stream-error").hidden = false;
    } else {
      previousAnswer?.(result);
      if (result.resumed) refresh();
    }
  };
  async function refresh() {
    const current = ++sequence;
    if (location.hash !== "#play") return;
    byId("stream-error").hidden = true;
    byId("stream-status").textContent = "Checking your connection…";
    byId("stream-games").replaceChildren();
    byId("stream-empty").hidden = false;
    byId("stream-pair").hidden = true;
    try {
      const computers = await (await fetch("/computers.json", { cache: "no-store" })).json();
      if (current !== sequence || location.hash !== "#play") return;
      const owners = (computers.computers || []).filter((computer) => computer.owner);
      select.replaceChildren(...owners.map((computer) => {
        const option = document.createElement("option");
        option.value = computer.host; option.textContent = computer.name || computer.host;
        return option;
      }));
      const computer = owners.find((item) => item.host === chosen) || owners[0];
      byId("stream-computer-label").hidden = owners.length < 2;
      if (!computer) {
        byId("play").classList.remove("stream-ready");
        byId("stream-setup-details").open = true;
        byId("stream-pc-name").textContent = "Your PC";
        byId("stream-status").textContent = "Sign in to your PC to see your game library.";
        return;
      }
      chosen = computer.host; select.value = chosen;
      const state = await (await fetch(`/stream.json?${new URLSearchParams({host: chosen})}`, {
        cache: "no-store", headers: { "X-Forge-Stream": "1" },
      })).json();
      if (current !== sequence) return;
      if (state.host && state.host !== chosen) {
        chosen = state.host;
        const selected = Array.from(select.options).find((item) => item.value === chosen);
        if (selected) select.value = chosen;
        else if (select.selectedIndex >= 0) select.options[select.selectedIndex].value = chosen;
      }
      byId("stream-install").hidden = !!state.installed;
      if (state.error) throw new Error(state.error);
      const ready = state.installed && state.ready;
      if (!ready || !byId("play").classList.contains("stream-ready"))
        byId("stream-setup-details").open = !ready;
      byId("play").classList.toggle("stream-ready", !!ready);
      byId("stream-pc-name").textContent = state.name;
      byId("stream-pair").hidden = !state.installed;
      byId("stream-pair").textContent = state.ready ? "Reconnect Artemis" : "Connect Artemis";
      byId("stream-pair").href = `/stream-pair?${new URLSearchParams({host: chosen})}`;
      byId("stream-status").textContent = state.installed
        ? (state.ready ? "Ready to play. Tap a game to start streaming." : "Connect Artemis, tap OK to add the prefilled PC, then return here.")
        : "Your library is ready. Install Artemis to start playing.";
      if (state.setup_error) {
        byId("stream-error").textContent = state.setup_error;
        byId("stream-error").hidden = false;
      }
      byId("stream-empty").hidden = state.apps.length > 0;
      state.apps.slice().sort((first, second) => Number(!!second.cover) - Number(!!first.cover)).forEach((app, index) => {
        const card = document.createElement(ready ? "a" : "div");
        card.className = `stream-game stream-tone-${index % 4}`;
        if (ready) card.href = `/stream-open?${new URLSearchParams({host: chosen, app: app.uuid})}`;
        const art = document.createElement("span"); art.className = "stream-game-art";
        art.setAttribute("aria-hidden", "true");
        if (typeof app.cover === "string" && (app.cover.startsWith("data:image/jpeg;base64,")
            || /^https:\/\/cdn\.akamai\.steamstatic\.com\/steam\/apps\/[1-9][0-9]{0,9}\/library_600x900_2x\.jpg$/.test(app.cover))) {
          const image = document.createElement("img"); image.src = app.cover; image.alt = "";
          image.loading = "lazy"; image.decoding = "async"; image.referrerPolicy = "no-referrer";
          image.addEventListener("error", () => { image.remove(); card.classList.remove("stream-has-cover"); });
          art.append(image); card.classList.add("stream-has-cover");
        } else {
          const icon = document.createElementNS("http://www.w3.org/2000/svg", "svg");
          icon.setAttribute("viewBox", "0 0 64 64");
          const outline = document.createElementNS(icon.namespaceURI, "path");
          outline.setAttribute("d", /desktop/i.test(app.name)
            ? "M9 12h46v32H9z M23 54h18 M32 44v10"
            : "M19 19h26c8 0 15 28 9 30-5 2-11-9-14-9H24c-3 0-9 11-14 9-6-2 1-30 9-30z M19 26v12 M13 32h12 M43 27v2 M49 33v2");
          icon.append(outline); art.append(icon);
        }
        const title = document.createElement("strong"); title.textContent = app.name;
        const line = document.createElement("small"); line.textContent = ready ? "Play now  ↗" : (state.installed ? "Connect Artemis to play" : "Install Artemis to play");
        card.append(art, title, line); byId("stream-games").append(card);
      });
    } catch (error) {
      if (current === sequence) {
        byId("play").classList.remove("stream-ready");
        byId("stream-setup-details").open = true;
        byId("stream-status").textContent = error.message || "Could not reach your PC. Check Forge Link and try again.";
      }
    }
  }
  byId("stream-refresh").addEventListener("click", refresh);
  select.addEventListener("change", () => { chosen = select.value; refresh(); });
  byId("stream-signin").addEventListener("click", () => {
    history.replaceState(null, "", "/?play-login=1#home");
    showPage();
    byId("quick-login-home").hidden = false;
    byId("quick-signin").hidden = false;
    byId("quick-signin").open = true;
    byId("quick-login-form").hidden = false;
    byId("quick-go").textContent = "Sign in & return to Play";
    byId("quick-home-note").textContent = "Sign in to the computer you want to play on.";
    if (chosen) byId("quick-host").value = chosen;
    byId("quick-login-home").scrollIntoView({ block: "center" });
    byId("quick-user").focus();
  });
  window.addEventListener("hashchange", () => {
    if (location.hash !== "#home" && new URLSearchParams(location.search).has("play-login")) {
      history.replaceState(null, "", `/${location.hash}`);
    }
    refresh();
  });
  document.addEventListener("visibilitychange", () => { if (!document.hidden) refresh(); });
  refresh();
})();
