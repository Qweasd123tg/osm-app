(function (root) {
  "use strict";

  const icons = Object.freeze({
    home: "Дом",
    work: "Работа",
    favorite: "Закладка",
    star: "Избранное",
    pin: "Место",
    restaurant: "Ресторан",
    local_cafe: "Кафе",
    shopping_cart: "Магазин",
    school: "Учёба",
    park: "Парк",
    local_hospital: "Здоровье",
    sports_soccer: "Спорт",
    train: "Поезд",
    bus: "Автобус",
    bicycle: "Велосипед",
    hotel: "Отель",
    local_gas_station: "АЗС",
  });
  const colorNames = ["Синий", "Фиолетовый", "Розовый", "Красный", "Оранжевый", "Золотой", "Зелёный", "Бирюзовый"];
  const maxGraphemes = 4;
  const maxUnits = 128;
  const segmenter = typeof Intl.Segmenter === "function" ? new Intl.Segmenter(undefined, { granularity: "grapheme" }) : null;

  function graphemes(value) {
    return segmenter ? Array.from(segmenter.segment(value), item => item.segment) : Array.from(value);
  }

  function cleanText(value, editing = false) {
    if (typeof value !== "string") return "";
    // Keep emoji joiners, skin tones and variation selectors. Drop control
    // characters, isolated surrogates and directional overrides.
    const source = value.slice(0, 1024).replace(/[\p{Cc}\p{Cs}\u202A-\u202E\u2066-\u2069\u200B\uFEFF]/gu, "").trimStart();
    let result = "";
    for (const part of graphemes(source).slice(0, maxGraphemes)) {
      if (result.length + part.length > maxUnits) break;
      result += part;
    }
    return editing ? result : result.trimEnd();
  }

  const palette = () => root.SloiSavedPlaces.palette;
  const isColor = value => palette().includes(value);

  function normalize(marker) {
    if (!marker || typeof marker !== "object" || Array.isArray(marker)) return undefined;
    const result = {};
    const text = cleanText(marker.text);
    if (text) result.text = text;
    else if (typeof marker.icon === "string" && Object.hasOwn(icons, marker.icon)) result.icon = marker.icon;
    if (isColor(marker.color)) result.color = marker.color;
    return Object.keys(result).length ? result : undefined;
  }

  function color(marker, categoryColor) {
    return isColor(marker?.color) ? marker.color : isColor(categoryColor) ? categoryColor : palette()[0];
  }

  function ink(background) {
    const [r, g, b] = (isColor(background) ? background : palette()[0]).slice(1)
      .match(/../g).map(part => parseInt(part, 16) / 255)
      .map(value => value <= .04045 ? value / 12.92 : ((value + .055) / 1.055) ** 2.4);
    return .2126 * r + .7152 * g + .0722 * b > .20 ? "#16181c" : "#fff";
  }

  function glyph(marker, fallbackIcon = "favorite") {
    const style = normalize(marker);
    if (style?.text) return null;
    const symbols = root.SloiRouteSymbols;
    return symbols.create(style?.icon || fallbackIcon, "bookmark-symbol", true)
      || symbols.create("favorite", "bookmark-symbol", true);
  }

  function node(tag, className, value) {
    const element = root.document.createElement(tag);
    if (className) element.className = className;
    if (value != null) element.textContent = value;
    return element;
  }

  function button(className, label, action) {
    const control = node("button", className);
    control.type = "button";
    control.setAttribute("aria-label", label);
    control.title = label;
    control.addEventListener("click", action);
    return control;
  }

  function badge(item, fallbackIcon, categoryColor) {
    const style = normalize(item?.marker);
    const result = node("span", "bookmark-glyph");
    const background = color(style, categoryColor);
    result.style.setProperty("--bookmark-glyph-color", background);
    result.style.setProperty("--bookmark-glyph-ink", ink(background));
    result.setAttribute("aria-hidden", "true");
    if (style?.text) {
      const text = node("span", "bookmark-glyph-text", style.text);
      text.dir = "auto";
      const length = graphemes(style.text).length;
      result.dataset.length = String(length);
      result.append(text);
    } else result.append(glyph(style, fallbackIcon));
    return result;
  }

  function editor({ marker, fallbackIcon = "favorite", categoryColor } = {}) {
    let current = normalize(marker) || {};
    const details = node("details", "bookmark-style");
    const summary = node("summary", "bookmark-style-summary");
    const preview = node("span", "bookmark-style-preview");
    const heading = node("span", "bookmark-style-heading", "Значок и цвет");
    const chevron = root.SloiRouteSymbols.create("expand", "bookmark-style-chevron", true);
    summary.append(preview, heading, chevron);
    const fields = node("div", "bookmark-style-fields");
    details.append(summary, fields);

    const choices = node("div", "bookmark-style-icons");
    choices.setAttribute("role", "group");
    choices.setAttribute("aria-label", "Значок закладки");
    const iconButtons = new Map();
    function chooseIcon(name) {
      delete current.text;
      if (name) current.icon = name;
      else delete current.icon;
      input.value = "";
      refresh();
    }
    const auto = button("bookmark-style-icon bookmark-style-auto", "Автоматический значок", () => chooseIcon(""));
    auto.textContent = "Авто";
    iconButtons.set("", auto);
    choices.append(auto);
    for (const [name, label] of Object.entries(icons)) {
      const item = button("bookmark-style-icon", label, () => chooseIcon(name));
      item.append(glyph({ icon: name }));
      iconButtons.set(name, item);
      choices.append(item);
    }
    fields.append(choices);

    const textLabel = node("label", "bookmark-style-text-label");
    const textHeading = node("span", "bookmark-style-text-heading");
    const count = node("span", "bookmark-style-count");
    textHeading.append(node("span", "", "Текст или эмодзи"), count);
    const input = node("input", "bookmark-style-input");
    input.type = "text";
    input.placeholder = "Например, БЦ или 🏠";
    input.autocomplete = "off";
    input.spellcheck = false;
    input.enterKeyHint = "done";
    input.dir = "auto";
    input.value = current.text || "";
    textLabel.append(textHeading, input);
    fields.append(textLabel);

    let composing = false;
    function updateText() {
      const edited = cleanText(input.value, true);
      if (edited !== input.value) input.value = edited;
      const text = edited.trimEnd();
      if (text) {
        current.text = text;
        delete current.icon;
      } else delete current.text;
      refresh();
    }
    input.addEventListener("compositionstart", () => { composing = true; });
    input.addEventListener("compositionend", () => { composing = false; updateText(); });
    input.addEventListener("input", () => { if (!composing) updateText(); });
    input.addEventListener("keydown", event => {
      if (event.key === "Enter" && !event.isComposing && !composing) {
        event.preventDefault();
        updateText();
        input.blur();
      }
    });

    const paletteHeading = node("p", "bookmark-style-color-label", "Цвет");
    const colors = node("div", "bookmark-style-colors");
    colors.setAttribute("role", "group");
    colors.setAttribute("aria-label", "Цвет значка");
    function chooseColor(value) {
      if (value) current.color = value;
      else delete current.color;
      refresh();
    }
    const inherit = button("bookmark-style-inherit", "Цвет категории", () => chooseColor(""));
    const inheritedSwatch = node("span", "bookmark-style-swatch");
    inherit.append(inheritedSwatch, node("span", "", "Из категории"), root.SloiRouteSymbols.create("check", "bookmark-style-check", true));
    const colorButtons = new Map([["", inherit]]);
    colors.append(inherit);
    for (const [index, value] of palette().entries()) {
      const control = button("bookmark-style-color", colorNames[index] || value, () => chooseColor(value));
      const swatch = node("span", "bookmark-style-swatch");
      swatch.style.setProperty("--bookmark-swatch-color", value);
      swatch.style.setProperty("--bookmark-swatch-ink", ink(value));
      swatch.append(root.SloiRouteSymbols.create("check", "bookmark-style-check", true));
      control.append(swatch);
      colorButtons.set(value, control);
      colors.append(control);
    }
    fields.append(paletteHeading, colors);

    function refresh() {
      preview.replaceChildren(badge({ marker: current }, fallbackIcon, categoryColor));
      count.textContent = graphemes(input.value).length + " / " + maxGraphemes;
      for (const [name, item] of iconButtons) {
        item.setAttribute("aria-pressed", String(!current.text && (current.icon || "") === name));
      }
      const inherited = color(undefined, categoryColor);
      inheritedSwatch.style.setProperty("--bookmark-swatch-color", inherited);
      for (const [value, control] of colorButtons) control.setAttribute("aria-pressed", String((current.color || "") === value));
    }
    refresh();

    return {
      element: details,
      value() {
        if (composing) return normalize({ ...current, text: input.value });
        return normalize(current);
      },
      setCategoryColor(value) {
        categoryColor = value;
        refresh();
      },
      setFallbackIcon(value) {
        fallbackIcon = value;
        refresh();
      },
    };
  }

  root.SloiBookmarkStyle = Object.freeze({ normalize, color, ink, glyph, badge, editor });
})(typeof window === "undefined" ? globalThis : window);
