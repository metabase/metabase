const { execFileSync } = require("node:child_process");
const fs = require("node:fs");
const os = require("node:os");
const path = require("node:path");

const { collectAndAverageTimings } = require("./average-e2e-timings");
const { buildMatrix } = require("./build-e2e-matrix");
const {
  extractChangedTimings,
  readTimings,
} = require("./extract-changed-timings");

const first = "../test/scenarios/first.cy.spec.js";
const second = "../test/scenarios/folder/second.cy.spec.ts";
const removed = "../test/scenarios/deleted.cy.spec.js";
const baseline = {
  durations: [
    { spec: first, duration: 100 },
    { spec: second, duration: 200 },
    { spec: removed, duration: 300 },
  ],
};

/** @type {string[]} */
const roots = [];
afterEach(() => {
  for (const root of roots.splice(0)) {
    fs.rmSync(root, { recursive: true, force: true });
  }
});

function setup() {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), "timings-test-"));
  roots.push(root);
  const file = path.join(root, "e2e/support/timings.json");
  fs.mkdirSync(path.dirname(file), { recursive: true });
  fs.writeFileSync(file, JSON.stringify(baseline));
  for (const spec of [first, second]) {
    const specPath = path.resolve(path.dirname(file), spec);
    fs.mkdirSync(path.dirname(specPath), { recursive: true });
    fs.writeFileSync(specPath, "");
  }

  /** @param {unknown} contents */
  function archive(contents, raw = false) {
    fs.writeFileSync(
      path.join(root, "runTimings.json"),
      raw ? String(contents) : JSON.stringify(contents),
    );
    return execFileSync("zip", ["-q", "-", "runTimings.json"], { cwd: root });
  }

  /** @param {Buffer[]} archives */
  function options(archives) {
    const artifacts = archives.map((_, id) => ({
      id,
      name: "merged-e2e-timings",
      expired: false,
      created_at: new Date().toISOString(),
    }));
    return {
      github: {
        rest: {
          actions: {
            listArtifactsForRepo: async () => ({ data: { artifacts } }),
            /** @param {{artifact_id:number}} request */
            downloadArtifact: async ({ artifact_id }) => ({
              data: archives[artifact_id],
            }),
          },
        },
      },
      context: { repo: { owner: "test", repo: "test" } },
      existingTimingsPath: file,
    };
  }

  return {
    archive,
    options,
    read: () => fs.readFileSync(file, "utf8"),
    file,
  };
}

describe("daily E2E timings", () => {
  it("applies only changed rows without erasing unchanged specs or keeping deleted ones", async () => {
    const { archive, options, read } = setup();
    const updates = [400, 600].map(
      (duration) =>
        extractChangedTimings({
          oldTimings: baseline,
          newTimings: {
            durations: [
              { spec: "e2e/test/scenarios/first.cy.spec.js", duration },
              { spec: second, duration: 200 },
            ],
          },
        }).changedTimings,
    );
    await expect(
      collectAndAverageTimings(
        options(updates.map((update) => archive(update))),
      ),
    ).resolves.toEqual({ artifactCount: 2 });
    expect(JSON.parse(read())).toEqual({
      durations: [
        { spec: first, duration: 500 },
        { spec: second, duration: 200 },
      ],
    });
  });

  it("keeps the full-suite runner count when only one shard reports changes", async () => {
    const { archive, options, read, file } = setup();
    const minute = 60_000;
    const previous = {
      durations: [
        { spec: first, duration: 8 * minute },
        { spec: second, duration: 8 * minute },
      ],
    };
    fs.writeFileSync(file, JSON.stringify(previous));
    await collectAndAverageTimings(
      options([
        archive({ durations: [{ spec: first, duration: 7 * minute }] }),
      ]),
    );
    const durations = Array.from(
      readTimings(JSON.parse(read())),
      ([spec, duration]) => ({ spec, duration }),
    );
    const matrix = buildMatrix({
      java: 25,
      defaultRunner: "test",
      specFiles: null,
      maxJobs: 30,
      targetRunnerMinutes: 12,
      timings: { durations },
    });
    expect(matrix.regularChunks).toBe(2);
  });

  it("isolates a corrupt run and only counts artifacts with live measurements", async () => {
    const { archive, options, read, file } = setup();
    const newSpec = "../test/scenarios/new.cy.spec.tsx";
    fs.writeFileSync(path.resolve(path.dirname(file), newSpec), "");
    const runs = [
      archive("{bad json", true),
      archive({ durations: [{ spec: removed, duration: 800 }] }),
      archive({
        durations: [
          { spec: "e2e/test/scenarios/new.cy.spec.tsx", duration: 30 },
          { spec: first, duration: -1 },
          null,
          { spec: second, duration: "unknown" },
        ],
      }),
      archive({ durations: [{ spec: newSpec, duration: 60 }] }),
    ];
    await expect(collectAndAverageTimings(options(runs))).resolves.toEqual({
      artifactCount: 2,
    });
    expect(JSON.parse(read())).toEqual({
      durations: [
        { spec: first, duration: 100 },
        { spec: second, duration: 200 },
        { spec: newSpec, duration: 45 },
      ],
    });
  });

  it("does not replace the file when no current spec has a valid measurement", async () => {
    const { archive, options, read } = setup();
    const original = read();
    await expect(
      collectAndAverageTimings(
        options([
          archive({ durations: [null, { spec: removed, duration: 100 }] }),
          archive({ durations: "unexpected" }),
        ]),
      ),
    ).rejects.toThrow("No valid timing data");
    expect(read()).toBe(original);
  });

  it("keeps a measured zero and accepts just one sample per spec per run", async () => {
    const { archive, options, read } = setup();
    await collectAndAverageTimings(
      options([
        archive({
          durations: [
            { spec: first, duration: 100 },
            { spec: "e2e/test/scenarios/first.cy.spec.js", duration: 0 },
          ],
        }),
        archive({ durations: [{ spec: first, duration: 80 }] }),
      ]),
    );
    expect(readTimings(JSON.parse(read())).get(first)).toBe(40);
    expect(
      extractChangedTimings({
        oldTimings: { durations: [{ spec: first, duration: 0 }] },
        newTimings: {
          durations: [
            { spec: "e2e/test/scenarios/first.cy.spec.js", duration: 0 },
          ],
        },
      }).hasChanges,
    ).toBe(false);
  });

  it("does not double count a run repeated on the next page", async () => {
    const { archive, options, read } = setup();
    const input = options([
      archive({ durations: [{ spec: first, duration: 100 }] }),
      archive({ durations: [{ spec: first, duration: 200 }] }),
    ]);
    const { actions } = input.github.rest;
    const {
      data: { artifacts },
    } = await actions.listArtifactsForRepo();
    const expired = { ...artifacts[0], expired: true };
    actions.listArtifactsForRepo = jest
      .fn()
      .mockResolvedValueOnce({
        data: { artifacts: [...Array(99).fill(expired), artifacts[0]] },
      })
      .mockResolvedValueOnce({ data: { artifacts } });
    await expect(collectAndAverageTimings(input)).resolves.toEqual({
      artifactCount: 2,
    });
    expect(readTimings(JSON.parse(read())).get(first)).toBe(150);
  });

  it("does not publish an incomplete averaging window when listing fails mid-page", async () => {
    const { archive, options, read } = setup();
    const input = options([
      archive({ durations: [{ spec: first, duration: 900 }] }),
    ]);
    const { actions } = input.github.rest;
    const original = read();
    const {
      data: { artifacts },
    } = await actions.listArtifactsForRepo();
    actions.listArtifactsForRepo = jest
      .fn()
      .mockResolvedValueOnce({
        data: { artifacts: Array(100).fill(artifacts[0]) },
      })
      .mockRejectedValueOnce(new Error("list failed"));
    await expect(collectAndAverageTimings(input)).rejects.toThrow(
      "list failed",
    );
    expect(read()).toBe(original);
  });
});
