// Builds the third-party assets of the web page into src/main/resources/static/assets:
//   editor.js      CodeMirror 6 with the JSON language, bundled from src/editor.js
//   basecoat.css   Basecoat (shadcn/ui for plain HTML), the standalone stylesheet
//   basecoat.js    Basecoat scripts: the core and the tabs
//   THIRD-PARTY-LICENSES.txt
// Run with: npm ci && npm run build. The output is committed, so that the Maven build needs no Node.
import { build } from "esbuild";
import { copyFileSync, existsSync, readFileSync, readdirSync, writeFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

const here = dirname(fileURLToPath(import.meta.url));
const out = join(here, "../src/main/resources/static/assets");
const modules = join(here, "node_modules");

const result = await build({
  entryPoints: [join(here, "src/editor.js")],
  bundle: true,
  minify: true,
  format: "iife",
  globalName: "FhirEditor",
  target: "es2020",
  legalComments: "none",
  metafile: true,
  outfile: join(out, "editor.js"),
});

const basecoat = join(modules, "basecoat-css/dist");
copyFileSync(join(basecoat, "basecoat.cdn.min.css"), join(out, "basecoat.css"));
writeFileSync(
  join(out, "basecoat.js"),
  ["basecoat.min.js", "tabs.min.js"].map((file) => readFileSync(join(basecoat, "js", file), "utf8").trim()).join("\n") + "\n",
);

// Licenses of everything that ended up in the output.
const packages = new Set(["basecoat-css"]);
for (const input of Object.keys(result.metafile.inputs)) {
  const match = input.replaceAll("\\", "/").match(/node_modules\/((?:@[^/]+\/)?[^/]+)\//);
  if (match) packages.add(match[1]);
}
let licenses =
  "Third-party software in this directory (editor.js, basecoat.css, basecoat.js).\n" +
  "basecoat.css also contains parts of Tailwind CSS (MIT License, https://tailwindcss.com).\n";
for (const name of [...packages].sort()) {
  const dir = join(modules, name);
  const manifest = JSON.parse(readFileSync(join(dir, "package.json"), "utf8"));
  const file = readdirSync(dir).find((f) => /^licen[sc]e/i.test(f));
  licenses += `\n${"=".repeat(78)}\n${name} ${manifest.version} (${manifest.license})\n${"=".repeat(78)}\n\n`;
  licenses += file && existsSync(join(dir, file)) ? readFileSync(join(dir, file), "utf8").trim() + "\n" : "(no license file in the package)\n";
}
writeFileSync(join(out, "THIRD-PARTY-LICENSES.txt"), licenses.replaceAll("\r\n", "\n"));
console.log([...packages].sort().join("\n"));
