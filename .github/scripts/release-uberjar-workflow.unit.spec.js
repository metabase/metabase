const { execFileSync, spawnSync } = require("node:child_process");
const fs = require("node:fs");
const os = require("node:os");
const path = require("node:path");
const vm = require("node:vm");
const yaml = require("js-yaml");

function jobs(name) {
  return yaml.load(
    fs.readFileSync(
      path.join(__dirname, "../workflows", name + ".yml"),
      "utf8",
    ),
  ).jobs;
}

const builder = jobs("uberjar");
const release = jobs("tag-for-release");

it.each([
  [true, true, []],
  [true, false, ["oss"]],
  [false, true, ["ee"]],
  [false, false, ["ee", "oss"]],
])(
  "selects missing editions for EE hit %s and OSS hit %s",
  (ee, oss, expected) => {
    const output = {};
    const script = builder.setup.steps.find((s) => s.id === "matrix").with
      .script;
    vm.runInNewContext(script, {
      process: { env: { EE_HIT: String(ee), OSS_HIT: String(oss) } },
      core: {
        info: () => {},
        setOutput: (name, value) => {
          output[name] = value;
        },
      },
    });
    expect(JSON.parse(output.build_editions)).toEqual(expected);
  },
);

describe("artifact probe and download", () => {
  const action = yaml.load(
    fs.readFileSync(
      path.join(__dirname, "../actions/fetch-artifact/action.yml"),
      "utf8",
    ),
  );
  const name = "metabase-ee-fixture-sha-uberjar";
  async function fetchJar(download, downloadArtifact) {
    const script = action.runs.steps[0].with.script.replace(
      /\$\{\{ inputs\.([\w-]+) \}\}/g,
      (_, key) =>
        ({
          release: "false",
          download: String(download),
          edition: "ee",
          commit: "fixture-sha",
        })[key],
    );
    const output = {};
    const files = {};
    await vm.runInNewContext("(async () => {" + script + "})()", {
      require: (key) =>
        key === "fs"
          ? {
              writeFileSync: (p, bytes) => {
                files[p] = bytes;
              },
            }
          : require("../actions/fetch-artifact/find-artifact.cjs"),
      process: { env: { GITHUB_WORKSPACE: "/fixture" } },
      Buffer,
      console: { log() {} },
      setTimeout: (resolve) => resolve(),
      context: { repo: { owner: "metabase", repo: "metabase" } },
      github: {
        rest: {
          actions: {
            downloadArtifact,
            listArtifactsForRepo: async () => ({
              headers: {},
              data: {
                artifacts: [
                  { id: 1, expired: true, name },
                  { id: 2, expired: false, name },
                ],
              },
            }),
          },
        },
      },
      core: {
        setOutput: (key, value) => {
          output[key] = value;
        },
      },
    });
    return { output, files };
  }

  it("probes without downloading and fetches the live duplicate when stamping", async () => {
    const download = jest
      .fn()
      .mockResolvedValue({ data: Buffer.from("archive") });
    expect((await fetchJar(false, download)).output["fetch-hit"]).toBe("true");
    expect(download).not.toHaveBeenCalled();
    expect((await fetchJar(true, download)).files["/fixture/mb.zip"]).toEqual(
      Buffer.from("archive"),
    );
    expect(download).toHaveBeenCalledWith(
      expect.objectContaining({ artifact_id: 2 }),
    );
  });

  it("propagates a failed download instead of reporting an artifact miss", async () => {
    await expect(
      fetchJar(true, jest.fn().mockRejectedValue(Error("download failed"))),
    ).rejects.toThrow("download failed");
  });
});

describe("release validation", () => {
  let cwd;
  beforeEach(() => {
    cwd = fs.mkdtempSync(path.join(os.tmpdir(), "release-uberjar-"));
  });
  afterEach(() => {
    fs.rmSync(cwd, { recursive: true, force: true });
  });

  function run(script, env) {
    return spawnSync("bash", ["-e", "-c", script], {
      cwd,
      env: { ...process.env, ...env },
      encoding: "utf8",
    });
  }

  it("only accepts a full SHA reachable from the exact release branch", () => {
    const git = (...args) =>
      execFileSync("git", args, { cwd, encoding: "utf8" }).trim();
    git("init", "--quiet");
    const commit = () => {
      git(
        "-c",
        "user.name=test",
        "-c",
        "user.email=test@example.org",
        "-c",
        "commit.gpgsign=false",
        "commit",
        "--allow-empty",
        "-qm",
        "fixture",
      );
      return git("rev-parse", "HEAD");
    };
    const target = commit();
    git("update-ref", "refs/remotes/origin/release-x.58.x", target);
    const other = commit();
    git("update-ref", "refs/remotes/origin/release-x.58.x-next", other);
    const script = release["check-commit"].steps.at(-1).run;
    const verify = (sha) =>
      run(script, { RELEASE_BRANCH: "release-x.58.x", RELEASE_SHA: sha })
        .status;
    expect(verify(target)).toBe(0);
    expect(verify(target.slice(0, 8))).not.toBe(0);
    expect(verify(other)).not.toBe(0);
  });

  it.each([["frontend"], ["backend"], ["both"], ["wrong commit"]])(
    "checks the release JAR fixture: %s",
    (which) => {
      const files = (
        ["both", "wrong commit"].includes(which)
          ? ["frontend", "backend"]
          : [which]
      ).map((s) => `license-${s}-third-party.txt`);
      files.forEach((f) => fs.writeFileSync(path.join(cwd, f), "fixture"));
      fs.writeFileSync(
        path.join(cwd, "version.properties"),
        "hash=" + (which === "wrong commit" ? "badcafe" : "1234567"),
      );
      execFileSync(
        "zip",
        ["-q", "metabase.jar", "version.properties", ...files],
        { cwd },
      );
      const script = release["tag-uberjar-for-release"].steps.find(
        (s) => s.name === "Verify release JAR before stamping",
      ).run;
      const sha = "1234567" + "a".repeat(33);
      const result = run(script, { EDITION: "ee", RELEASE_SHA: sha });
      expect(result.status).toBe(which === "both" ? 0 : 1);
      expect(result.stdout.includes("ee " + sha)).toBe(which !== "both");
    },
  );
});
