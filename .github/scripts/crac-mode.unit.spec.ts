import { execFileSync } from "child_process";
import { mkdtempSync, readFileSync, readdirSync, rmSync } from "fs";
import { tmpdir } from "os";
import { join } from "path";

import { load } from "js-yaml";

const GITHUB = join(__dirname, "..");
const GATE = join("workflows", "test.gate.yml");

type Step = { id?: string; run?: string };
type Workflow = { jobs?: Record<string, { steps?: Step[] } | undefined> };

const cracStep = () => {
  // js-yaml returns `unknown`; this is the slice of the workflow schema read here.
  const gate = load(readFileSync(join(GITHUB, GATE), "utf8")) as Workflow;
  const step = gate.jobs?.["should-run"]?.steps?.find(
    ({ id }) => id === "crac",
  );
  if (!step?.run) {
    throw new Error("test.gate.yml has no crac step");
  }
  return step.run;
};

const decide = (env: Record<string, string>) => {
  const dir = mkdtempSync(join(tmpdir(), "crac-mode-"));
  const output = join(dir, "output");
  try {
    execFileSync("bash", ["-e", "-c", cracStep()], {
      stdio: "pipe",
      env: {
        PATH: process.env.PATH,
        NODE_ENV: "test",
        GITHUB_OUTPUT: output,
        ENABLED: "",
        EVENT: "pull_request",
        HEAD_REF: "some-feature",
        BASE_REF: "master",
        ON_FOR_BRANCHES: "",
        ...env,
      },
    });
    return readFileSync(output, "utf8").trim();
  } finally {
    rmSync(dir, { recursive: true });
  }
};

describe("the CRaC mode of a run", () => {
  it("is off for a pull request unless the variable is exactly true", () => {
    expect(decide({ ENABLED: "" })).toBe("crac=false");
    expect(decide({ ENABLED: "false" })).toBe("crac=false");
    expect(decide({ ENABLED: "TRUE" })).toBe("crac=false");
    expect(decide({ ENABLED: "1" })).toBe("crac=false");
  });

  it("is on for a pull request when the variable is true", () => {
    expect(decide({ ENABLED: "true" })).toBe("crac=true");
  });

  it.each(["push", "merge_group", "workflow_dispatch", "schedule"])(
    "is off for a %s run whatever the variable and the branch list say",
    (EVENT) => {
      expect(
        decide({
          ENABLED: "true",
          EVENT,
          HEAD_REF: "",
          ON_FOR_BRANCHES: "some-feature",
        }),
      ).toBe("crac=false");
    },
  );

  it("is on for a listed head branch while the variable is off", () => {
    const ON_FOR_BRANCHES = "crac-1 crac-2";
    expect(decide({ HEAD_REF: "crac-2", ON_FOR_BRANCHES })).toBe("crac=true");
    expect(decide({ HEAD_REF: "crac", ON_FOR_BRANCHES })).toBe("crac=false");
  });

  it("is off for a pull request into a release branch whatever the variable and the branch list say", () => {
    const BASE_REF = "release-x.66.x";
    expect(decide({ BASE_REF, ENABLED: "true" })).toBe("crac=false");
    expect(decide({ BASE_REF, ON_FOR_BRANCHES: "some-feature" })).toBe(
      "crac=false",
    );
  });

  it("is decided only by the gate", () => {
    const readers = ["workflows", "actions"]
      .flatMap((dir) =>
        readdirSync(join(GITHUB, dir), { recursive: true, encoding: "utf8" })
          .filter((file) => /\.ya?ml$/.test(file))
          .map((file) => join(dir, file)),
      )
      .filter((file) =>
        readFileSync(join(GITHUB, file), "utf8").includes("CI_CRAC_ENABLED"),
      );
    expect(readers).toEqual([GATE]);
  });
});
