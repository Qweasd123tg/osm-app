(function (root) {
  "use strict";

  function instruction(maneuver) {
    const { type, modifier, exit } = maneuver || {};
    if (type === "arrive") return { icon: "arrive", text: "Конец маршрута" };
    if (type === "roundabout" || type === "rotary") {
      return { icon: "roundabout", text: Number.isSafeInteger(exit) && exit > 0
        ? `На круге — ${exit}-й съезд` : "Въезд на круг" };
    }
    if (type === "exit roundabout" || type === "exit rotary") {
      return { icon: "roundabout", text: "Съезд с круга" };
    }
    if (!["turn", "continue", "end of road", "roundabout turn", "fork", "merge", "on ramp", "off ramp"].includes(type)) return null;
    if (modifier === "uturn") return { icon: "uturn", text: "Развернитесь" };
    if (modifier === "straight") return { icon: "straight", text: "Продолжайте прямо" };
    if (typeof modifier !== "string" || !/^(?:(?:slight|sharp) )?(?:left|right)$/u.test(modifier)) return null;
    const icon = modifier.endsWith("left") ? "left" : "right";
    const side = icon === "left" ? "налево" : "направо";
    const keep = icon === "left" ? "левее" : "правее";
    if (type === "fork") return { icon, text: `На развилке держитесь ${keep}` };
    if (type === "merge") return { icon, text: `На слиянии держитесь ${keep}` };
    if (type === "on ramp" || type === "off ramp") return { icon, text: `Съезд ${side}` };
    if (type === "roundabout turn") return { icon, text: `На круге поверните ${side}` };
    if (modifier.startsWith("slight")) return { icon, text: `Держитесь ${keep}` };
    return { icon, text: modifier.startsWith("sharp") ? `Резкий поворот ${side}` : `Поверните ${side}` };
  }

  function fromOSRM(route) {
    const cues = [];
    if (!Array.isArray(route?.legs)) return cues;
    let at = 0;
    for (const [index, leg] of route.legs.entries()) {
      if (!Array.isArray(leg?.steps) || !leg.steps.length) break;
      for (const step of leg.steps) {
        // A step begins at its maneuver. Unknown maneuvers still contribute
        // distance, but a missing distance makes every later offset unreliable.
        if (!Number.isFinite(step?.distance) || step.distance < 0 || at + step.distance > Number.MAX_SAFE_INTEGER) return cues;
        const cue = instruction(step.maneuver);
        if (cue && (cue.icon !== "arrive" || index === route.legs.length - 1 && step === leg.steps.at(-1))) {
          cues.push({ at, ...cue });
        }
        at += step.distance;
      }
    }
    return cues;
  }

  function next(cues, traveledMeters) {
    if (!Array.isArray(cues) || !Number.isFinite(traveledMeters) || traveledMeters < 0) return null;
    const cue = cues.find(item => Number.isFinite(item?.at) && item.at >= traveledMeters);
    return cue ? { ...cue, distance: cue.at - traveledMeters } : null;
  }

  function createLookup(cues) {
    // Planned route cues are fixed. Validate the order once when navigation
    // starts, allowing old cached routes with missing or unordered cues.
    const linear = traveledMeters => next(cues, traveledMeters);
    if (!Array.isArray(cues) || cues.length < 32) return linear;
    let previous = -Infinity;
    for (const cue of cues) {
      if (!Number.isFinite(cue?.at) || cue.at < previous) return linear;
      previous = cue.at;
    }
    return traveledMeters => {
      if (!Number.isFinite(traveledMeters) || traveledMeters < 0) return null;
      let left = 0, right = cues.length;
      while (left < right) {
        const middle = Math.floor((left + right) / 2);
        if (cues[middle].at < traveledMeters) left = middle + 1;
        else right = middle;
      }
      const cue = cues[left];
      return cue ? { ...cue, distance: cue.at - traveledMeters } : null;
    };
  }

  root.SloiRoadCues = Object.freeze({ fromOSRM, next, createLookup });
})(typeof window !== "undefined" ? window : globalThis);
