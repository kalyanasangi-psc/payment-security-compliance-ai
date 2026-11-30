// Renders every ```mermaid block in the given files (default: documentation/architecture/**/*.md).
// Exit 1 if any block fails to render. Used by `make docs-check` and the Claude post-edit hook.
import { execFileSync } from "node:child_process";
import { mkdtempSync, readFileSync, readdirSync, statSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join, relative, resolve } from "node:path";
import { fileURLToPath } from "node:url";

const here = dirname(fileURLToPath(import.meta.url));
const repo = resolve(here, "../..");
const mmdc = join(here, "node_modules", ".bin", "mmdc");

function walk(dir) {
  return readdirSync(dir).flatMap((name) => {
    const p = join(dir, name);
    return statSync(p).isDirectory() ? walk(p) : p.endsWith(".md") ? [p] : [];
  });
}

const files = process.argv.length > 2 ? process.argv.slice(2).map((f) => resolve(f)) : walk(join(repo, "documentation", "architecture"));
const work = mkdtempSync(join(tmpdir(), "mmd-"));
const puppeteerConfig = join(work, "puppeteer.json");
writeFileSync(puppeteerConfig, JSON.stringify({ args: ["--no-sandbox"] }));
let total = 0;
const failures = [];
for (const file of files) {
  const blocks = [...readFileSync(file, "utf8").matchAll(/```mermaid\n([\s\S]*?)```/g)].map((m) => m[1]);
  blocks.forEach((block, i) => {
    total += 1;
    const input = join(work, `b${total}.mmd`);
    writeFileSync(input, block);
    try {
      execFileSync(mmdc, ["-q", "-i", input, "-o", join(work, `b${total}.svg`), "-p", puppeteerConfig], { stdio: "pipe" });
    } catch (e) {
      failures.push(`${relative(repo, file)}#${i + 1}: ${String(e.stderr || e.message).split("\n").find((l) => l.trim()) ?? "render failed"}`);
    }
  });
}
console.log(`Mermaid: ${total - failures.length}/${total} rendered`);
for (const f of failures) console.error(`FAIL ${f}`);
process.exit(failures.length ? 1 : 0);
