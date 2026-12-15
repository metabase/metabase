// Moves images a PR adds under docs/ to cdn.metabase.com and points the Markdown links at them.
// Takes the PR's changed files on stdin, one per line.
import { spawnSync } from "node:child_process";
import { createHash } from "node:crypto";
import { readFileSync, readdirSync, unlinkSync, writeFileSync } from "node:fs";
import path from "node:path";

const CONTENT_TYPES: Record<string, string> = {
  ".png": "image/png",
  ".gif": "image/gif",
};

export const cdnKey = (bytes: Uint8Array, repoPath: string) =>
  `docs/${createHash("sha256").update(bytes).digest("hex")}/${path.posix
    .basename(repoPath)
    .replace(/[^A-Za-z0-9._-]/g, "-")}`;

export function imageSize(bytes: Buffer) {
  if (bytes.toString("latin1", 1, 4) === "PNG") {
    return { width: bytes.readUInt32BE(16), height: bytes.readUInt32BE(20) };
  }
  if (bytes.toString("latin1", 0, 4) === "GIF8") {
    return { width: bytes.readUInt16LE(6), height: bytes.readUInt16LE(8) };
  }
  throw new Error("not a PNG or GIF");
}

export function rewriteMarkdown(
  text: string,
  mdRepoPath: string,
  urlByRepoPath: Map<string, string>,
  sizeByUrl: Map<string, ReturnType<typeof imageSize>>,
) {
  const resolve = (dest: string) => {
    const [, file, suffix] = dest.match(/^([^#?]*)(.*)$/)!;
    let decoded = file;
    try {
      decoded = decodeURIComponent(file);
    } catch {}
    const target = path.posix.join(path.posix.dirname(mdRepoPath), decoded);
    const url = dest.startsWith("/") ? undefined : urlByRepoPath.get(target);
    return { target, url, suffix };
  };
  const used = new Set<string>();
  const rewrite = (match: string, before: string, dest: string) => {
    const { target, url, suffix } = resolve(dest);
    if (!url) {
      return match;
    }
    used.add(target);
    return `${before}${url}${suffix}`;
  };

  const code: string[] = [];
  const masked = text.replace(
    /^[ \t]*(`{3,}|~{3,}).*\n[\s\S]*?(?:^[ \t]*\1.*$|(?![\s\S]))|(`+)(?!`).*?(?<!`)\2(?!`)/gm,
    (match) => `\0${code.push(match) - 1}\0`,
  );
  const rewritten = masked
    .replace(/(\]\()([^\s)]+)/g, rewrite)
    .replace(/^( {0,3}\[[^\]]+\]:[ \t]*)(\S+)/gm, rewrite)
    .replace(/(<img\s[^>]*?\bsrc\s*=\s*["'])([^"']+)/gi, rewrite);
  const urls = new Set(urlByRepoPath.values());
  const wrapped = rewritten.replace(
    /(?<!\[)!\[((?:[^[\]]|\[[^\]]*\])*)\]\(([^\s)#?]+)(\?[^\s)#]*)?(#gh-(?:dark|light)-mode-only)(\s+"[^"]*")?\)/g,
    (match, alt: string, url: string, query = "", suffix: string, title = "") =>
      urls.has(url)
        ? `[![${alt}](${url}${query}${title})](${url}${query}${suffix})`
        : match,
  );
  // Forms the rewrites above don't parse, so main() won't delete a file a page still needs.
  const missed = new Set(
    [...wrapped.matchAll(/[^\s"'()<>[\]=]+\.(?:png|gif)\b/gi)]
      .map(([ref]) => resolve(ref))
      .filter(({ url }) => url)
      .map(({ target }) => target),
  );
  // A themed image the wrap skipped would show in both themes on GitHub.
  const targetByUrl = new Map(
    [...urlByRepoPath].map(([target, url]) => [url, target]),
  );
  const cdnUrl = String.raw`(https://cdn\.metabase\.com/[^\s"'()?#]+)`;
  const themed = String.raw`${cdnUrl}[^\s"')]*#gh-(?:dark|light)-mode-only`;
  const inline = String.raw`!\[(?:[^[\]]|\[[^\]]*\])*\]\(`;
  const definition = String.raw`^ {0,3}\[[^\]]+\]:[ \t]*`;
  const html = String.raw`<img\s[^>]*?\bsrc\s*=\s*["']`;
  for (const form of [String.raw`(?<!\[)${inline}`, definition, html]) {
    for (const [, url] of wrapped.matchAll(new RegExp(form + themed, "gim"))) {
      const target = targetByUrl.get(url);
      if (target) {
        missed.add(target);
      }
    }
  }
  const sized = wrapped.replace(
    new RegExp(
      String.raw`(${inline}|${definition}|${html})${cdnUrl}(\?[^\s"')#]*)?`,
      "gim",
    ),
    (match, before: string, url: string, query: string = "") => {
      const size = sizeByUrl.get(url);
      if (!size) {
        return match;
      }
      const kept = query
        .slice(1)
        .split("&")
        .filter((p) => !/^([wh]=|$)/.test(p));
      const params = [...kept, `w=${size.width}`, `h=${size.height}`];
      return `${before}${url}?${params.join("&")}`;
    },
  );
  return {
    text: sized.replace(/\0(\d+)\0/g, (_, i) => code[Number(i)]),
    used,
    missed,
  };
}

function upload(file: string, key: string, bytes: Buffer) {
  const { width, height } = imageSize(bytes);
  const result = spawnSync(
    "aws",
    [
      "s3api",
      "put-object",
      "--bucket",
      process.env.BUCKET ?? "",
      "--key",
      key,
      "--body",
      file,
      "--content-type",
      CONTENT_TYPES[path.extname(file).toLowerCase()],
      "--cache-control",
      "public, max-age=31536000, immutable",
      "--metadata",
      `width=${width},height=${height}`,
      "--if-none-match",
      "*",
    ],
    { encoding: "utf8" },
  );
  // Keys are content hashes, so an existing object already holds these bytes.
  const exists = /PreconditionFailed|ConditionalRequestConflict/.test(
    result.stderr ?? "",
  );
  if (result.status !== 0 && !exists) {
    throw new Error(
      `Uploading ${file} failed: ${result.stderr?.trim() ?? result.error?.message}`,
    );
  }
}

function main() {
  const fail = (file: string, message: string) => {
    console.log(`::error file=${file}::${message}`);
    process.exitCode = 1;
  };
  const images = readFileSync(0, "utf8")
    .split("\n")
    .filter((f) => /^docs\/.+\.(png|gif|jpe?g|webp|avif)$/i.test(f));
  const candidates = images.filter((f) => /\.(png|gif)$/i.test(f));
  for (const f of images) {
    if (process.env.FORK) {
      fail(
        f,
        "Images can't be uploaded from a fork. Ask a maintainer to push this branch to metabase/metabase and open a new PR.",
      );
    } else if (!candidates.includes(f)) {
      fail(f, "Only PNG and GIF images are supported. Use PNG.");
    }
  }
  if (process.exitCode || candidates.length === 0) {
    return;
  }

  const pngs = candidates.filter((f) => /\.png$/i.test(f));
  if (pngs.length > 0) {
    // Lossless: same pixels, color profile kept.
    const result = spawnSync(
      "oxipng",
      ["--opt", "4", "--strip", "safe", ...pngs],
      { encoding: "utf8" },
    );
    if (result.status !== 0) {
      throw new Error(
        `oxipng failed: ${result.stderr?.trim() ?? result.error?.message}`,
      );
    }
  }

  const bytesByFile = new Map(candidates.map((f) => [f, readFileSync(f)]));
  const keyByFile = new Map(
    candidates.map((f) => [f, cdnKey(new Uint8Array(bytesByFile.get(f)!), f)]),
  );
  const urlByRepoPath = new Map(
    candidates.map((f) => [f, `https://cdn.metabase.com/${keyByFile.get(f)}`]),
  );
  const sizeByUrl = new Map(
    candidates.map((f) => [
      urlByRepoPath.get(f)!,
      imageSize(bytesByFile.get(f)!),
    ]),
  );
  const rewrites = new Map<string, string>();
  const used = new Set<string>();
  const missed: [string, string][] = [];
  const pages = readdirSync("docs", { recursive: true })
    .map((entry) => path.posix.join("docs", String(entry)))
    .filter((f) => f.endsWith(".md"));
  // The repo's GitHub front page shows a docs screenshot.
  for (const md of [...pages, "README.md"]) {
    const before = readFileSync(md, "utf8");
    const after = rewriteMarkdown(before, md, urlByRepoPath, sizeByUrl);
    after.used.forEach((f) => used.add(f));
    after.missed.forEach((f) => missed.push([md, f]));
    if (after.text !== before) {
      rewrites.set(md, after.text);
    }
  }
  for (const f of candidates.filter((f) => !used.has(f))) {
    fail(
      f,
      "No page links to this image inline, like ![alt](./images/x.png). Link it that way or remove it.",
    );
  }
  for (const [md, f] of missed.filter(([, f]) => used.has(f))) {
    fail(
      md,
      `This page refers to ${f} in a form the bot can't rewrite. Link it like ![alt](./images/x.png).`,
    );
  }
  if (process.exitCode) {
    return;
  }

  const moved = candidates.filter((f) => used.has(f));
  for (const f of moved) {
    upload(f, keyByFile.get(f)!, bytesByFile.get(f)!);
    console.log(`${f} -> ${urlByRepoPath.get(f)}`);
  }
  rewrites.forEach((text, md) => writeFileSync(md, text));
  moved.forEach((f) => unlinkSync(f));
}

// Bun sets `import.meta.main`; jest's types don't know it, and the spec must not run main().
if ((import.meta as ImportMeta & { main?: boolean }).main) {
  try {
    main();
  } catch (error) {
    console.log(`::error::${error instanceof Error ? error.message : error}`);
    process.exit(1);
  }
}
