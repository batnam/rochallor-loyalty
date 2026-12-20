// Material replaces each Mermaid source block with a responsive diagram.
function addDiagramControl(diagram) {
  const viewport = document.createElement("div");
  viewport.style.overflow = "auto";
  viewport.style.maxHeight = "75vh";
  viewport.tabIndex = 0;
  const button = document.createElement("button");
  button.type = "button";
  button.className = "md-button";
  button.textContent = "Enlarge diagram";
  button.setAttribute("aria-expanded", "false");
  diagram.before(button, viewport);
  viewport.append(diagram);
  button.addEventListener("click", () => {
    const expand = !diagram.style.width;
    if (expand) {
      // The SVG inside Material's shadow root stops growing at its natural width.
      const { width, height } = diagram.getBoundingClientRect();
      diagram.style.width = "10000px";
      diagram.style.width = Math.ceil(width * diagram.getBoundingClientRect().height / height) + "px";
    } else {
      diagram.style.width = "";
    }
    button.textContent = expand ? "Fit to page" : "Enlarge diagram";
    button.setAttribute("aria-expanded", String(expand));
  });
}

const article = document.querySelector("article.md-typeset");
if (article) {
  article.querySelectorAll("div.mermaid").forEach(addDiagramControl);
  new MutationObserver(records => {
    for (const record of records) {
      for (const node of record.addedNodes) {
        if (node.matches?.("div.mermaid")) addDiagramControl(node);
      }
    }
  }).observe(article, { childList: true });
}
