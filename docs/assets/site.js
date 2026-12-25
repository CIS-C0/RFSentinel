// A link to a question (qa.html#detect-flock) opens its answer.
(function () {
  function openHash() {
    var el = location.hash && document.getElementById(decodeURIComponent(location.hash.slice(1)));
    if (el && el.tagName === "DETAILS") { el.open = true; el.scrollIntoView(); }
  }
  openHash();
  window.addEventListener("hashchange", openHash);
})();
// Latest release: version label and a direct link to the signed APK. Falls back to the releases page.
(function () {
  var els = document.querySelectorAll("[data-apk]");
  if (!els.length || !window.fetch) return;
  fetch("https://api.github.com/repos/CIS-C0/RFSentinel/releases/latest")
    .then(function (r) { return r.ok ? r.json() : null; })
    .then(function (rel) {
      if (!rel) return;
      var apk = (rel.assets || []).filter(function (a) { return /-release\.apk$/.test(a.name); })[0];
      els.forEach(function (el) {
        if (apk) el.href = apk.browser_download_url;
        var v = el.querySelector("[data-version]");
        if (v) v.textContent = rel.tag_name;
      });
    }).catch(function () {});
})();
// Menu: closes on Escape, on a tap outside and when a link in it is followed.
(function () {
  var menu = document.querySelector(".menu");
  if (!menu) return;
  document.addEventListener("click", function (e) {
    if (menu.open && (!menu.contains(e.target) || e.target.closest(".panel a"))) menu.open = false;
  });
  document.addEventListener("keydown", function (e) {
    if (e.key === "Escape" && menu.open) { menu.open = false; menu.querySelector("summary").focus(); }
  });
})();
// Q&A: shows only the questions whose text holds every word typed.
(function () {
  var box = document.getElementById("find");
  if (!box) return;
  box.hidden = false;
  var input = box.querySelector("input"), said = box.querySelector("p");
  var all = [].map.call(document.querySelectorAll("details.faq"), function (d) { return { el: d, text: d.textContent.toLowerCase() }; });
  var rest = document.querySelectorAll(".faq-group > h2, .faq-toc");
  input.addEventListener("input", function () {
    var words = input.value.toLowerCase().split(/\s+/).filter(Boolean), n = 0;
    all.forEach(function (q) {
      var on = words.every(function (w) { return q.text.indexOf(w) >= 0; });
      q.el.hidden = !on; if (on) n++;
    });
    rest.forEach(function (el) { el.hidden = words.length > 0; });
    said.textContent = !words.length ? "" : n ? n + (n === 1 ? " answer" : " answers") : "No answer with these words. Try fewer, or ask on Discord.";
  });
})();
