// Check which roads get a route shield: evaluate the generated `roads_shields` layer (filter and
// icon) with the MapLibre style-spec evaluator on made-up road features.
//
// Shields are drawn only for networks of the US route numbering (network starting with "US:",
// assets/shields/shields.json). The Lake Erie Circle Tour (network GLCT, ref LECT) and any other
// network get no shield: the generic fallback shield once drew "LECT" on Erie's Bayfront Parkway.
//
// Usage (from the repo root, after generate_style.mjs and android/scripts/sync_assets.py style):
//   npm install --prefix data/map/npm @maplibre/maplibre-gl-style-spec@26.5.1
//   node packbuilder/map/style/check_shields_filter.mjs [style.json ...]
// Without arguments it checks the bundle and the app's copy, day and night. Exit code 1 on any
// wrong case.
import { readFileSync } from "node:fs";
import { createRequire } from "node:module";
import { dirname, join, resolve } from "node:path";
import { fileURLToPath } from "node:url";

const HERE = dirname(fileURLToPath(import.meta.url));
const REPO = resolve(HERE, "..", "..", "..");
const require = createRequire(join(REPO, "data", "map", "npm", "package.json"));
const spec = require("@maplibre/maplibre-gl-style-spec");
const shields = JSON.parse(readFileSync(join(REPO, "assets", "shields", "shields.json"), "utf8"));

const files = process.argv.length > 2 ? process.argv.slice(2) : [
  "packbuilder/map/style-bundle/day.json",
  "packbuilder/map/style-bundle/night.json",
  "android/app/src/main/assets/style/day.json",
  "android/app/src/main/assets/style/night.json",
].map((f) => join(REPO, f));

// [what, road properties, drawn?, shield icon when drawn]
const road = (kind, network, text) => ({ kind, ...(network === null ? {} : { network }), shield_text: text });
const cases = [
  ["Lake Erie Circle Tour on a major road", road("major_road", "GLCT", "LECT"), false],
  ["Lake Erie Circle Tour on a highway", road("highway", "GLCT", "LECT"), false],
  ["a shield text with no network", road("major_road", null, "12"), false],
  ["a network outside the US numbering", road("major_road", "NHS", "7"), false],
  ["PA 5", road("major_road", "US:PA", "5"), true, "US:PA-1char"],
  ["PA 5 Alternate", road("major_road", "US:PA:Alternate", "5"), true, "US:PA-1char"],
  ["I-79 on a highway", road("highway", "US:I", "79"), true, "US:I-2char"],
  ["US 20", road("major_road", "US:US", "20"), true, "US:US-2char"],
  ["PA Turnpike (US numbering, no shield of its own)", road("highway", "US:PA:Turnpike", "76"), true, "generic_shield-2char"],
  ["an Ohio route (US numbering, generic shield)", road("major_road", "US:OH", "7"), true, "generic_shield-1char"],
  // the stock parts of the filter stay
  ["PA 5 on a minor road", road("minor_road", "US:PA", "5"), false],
  ["a six-character shield text", road("major_road", "US:PA", "123456"), false],
];
// every network the shields table names gets its own shield
for (const rule of shields.networks) {
  for (const n of rule.networks) cases.push([`${n} from shields.json`, road("major_road", n, "5"), true, `${rule.shield}-1char`]);
}

let bad = 0;
for (const file of files) {
  const style = JSON.parse(readFileSync(file, "utf8"));
  const i = style.layers.findIndex((l) => l.id === "roads_shields");
  if (i < 0) { console.log(`${file}: no roads_shields layer`); bad++; continue; }
  const layer = style.layers[i];
  const filter = spec.featureFilter(layer.filter, `layers[${i}].filter`);
  const icon = spec.createExpression(layer.layout["icon-image"], `layers[${i}].layout.icon-image`, spec.latest.layout_symbol["icon-image"]);
  if (icon.result !== "success") throw new Error(`${file}: icon-image: ${icon.value.map((e) => e.message).join("; ")}`);
  const warn = console.warn;
  const warnings = [];
  console.warn = (...a) => warnings.push(a.join(" "));
  let ok = 0;
  for (const [what, properties, drawn, shield] of cases) {
    const feature = { type: 2, properties };
    const globals = { zoom: 15 };
    const got = filter.filter(globals, feature);
    const problems = [];
    if (got !== drawn) problems.push(drawn ? "not drawn, should be" : "drawn, should not be");
    if (drawn && got) {
      const name = icon.value.evaluate(globals, feature)?.name;
      if (name !== shield) problems.push(`shield ${name}, should be ${shield}`);
    }
    if (problems.length) { console.log(`  WRONG ${what} ${JSON.stringify(properties)}: ${problems.join(", ")}`); bad++; } else ok++;
  }
  console.warn = warn;
  for (const w of new Set(warnings)) { console.log(`  WRONG evaluation warning: ${w}`); bad++; }
  console.log(`${file}: roads_shields ${ok}/${cases.length} cases right`);
}
console.log(bad ? `${bad} wrong` : "all right");
process.exit(bad ? 1 : 0);
