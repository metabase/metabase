import { readFileSync, readdirSync } from "fs";
import { join } from "path";

import { load } from "js-yaml";

const GITHUB = join(__dirname, "..");
const WORKFLOWS = join(GITHUB, "workflows");
const ROOT = join(GITHUB, "..");

const PREPARE_CONTAINERS = "./.github/actions/e2e-prepare-containers";

type Step = { uses?: string; with?: Record<string, unknown> };
type Workflow = { jobs?: Record<string, { steps?: Step[] }> };
type Action = { inputs?: Record<string, { default?: unknown }> };

const NON_SERVICE_INPUTS = new Set(["username", "password", "mode"]);

/** Every `e2e-prepare-containers` step across the workflows, labelled with the job it lives in. */
const prepareContainerSteps = () =>
  readdirSync(WORKFLOWS)
    .filter((file) => file.endsWith(".yml") || file.endsWith(".yaml"))
    .flatMap((file) => {
      // `js-yaml` returns `unknown`; the shape we read back is the slice of the workflow schema
      // declared above, and a workflow that does not match it simply contributes no steps.
      const workflow = load(
        readFileSync(join(WORKFLOWS, file), "utf8"),
      ) as Workflow;

      return Object.entries(workflow.jobs ?? {}).flatMap(([job, { steps }]) =>
        (steps ?? [])
          .filter((step) => step.uses === PREPARE_CONTAINERS)
          .map((step) => ({
            where: `${file} / ${job}`,
            with: step.with ?? {},
          })),
      );
    });

const read = (...path: string[]) => readFileSync(join(ROOT, ...path), "utf8");

const serviceInputs = () => {
  // `js-yaml` returns `unknown`. We only read the `inputs` map from the action schema.
  const action = load(
    read(".github", "actions", "e2e-prepare-containers", "action.yml"),
  ) as Action;

  return Object.entries(action.inputs ?? {})
    .filter(([name]) => !NON_SERVICE_INPUTS.has(name))
    .map(([name, spec]) => [name, spec?.default ?? false] as const);
};

const normalizedServices = (
  stepWith: Record<string, unknown>,
  services: readonly (readonly [string, unknown])[],
) =>
  Object.fromEntries(
    services.map(([name, defaultValue]) => [
      name,
      stepWith[name] ?? defaultValue,
    ]),
  );

describe("e2e container setup", () => {
  it("finds the prepare-containers steps it is asserting over", () => {
    expect(prepareContainerSteps().length).toBeGreaterThan(0);
  });

  // The `:e2e` alias in deps.edn points the backend at both analytics collectors unconditionally,
  // so a job that starts one has to start the other. Letting them drift apart leaves a job posting
  // every event at a port nothing is listening on — bounded, thanks to the sender's circuit
  // breaker, but a confusing thing to find in a log.
  it("starts the Metabase Track sink wherever it starts Snowplow micro", () => {
    const missing = prepareContainerSteps()
      .filter(
        (step) => step.with.snowplow === true && step.with.metaplow !== true,
      )
      .map((step) => step.where);

    expect(missing).toEqual([]);
  });

  // Jobs that split `e2e-prepare-containers` into `mode: start` and `mode: wait` duplicate the
  // service flags. Drift between the pair leaves a container unwaited or blocks forever on a port
  // that was never started.
  it("pairs every start step with a wait step using the same service flags", () => {
    const services = serviceInputs();
    const byJob = new Map<string, Record<string, unknown>[]>();
    for (const step of prepareContainerSteps()) {
      const list = byJob.get(step.where) ?? [];
      list.push(step.with);
      byJob.set(step.where, list);
    }

    const splitJobs = [...byJob.entries()].filter(([, steps]) =>
      steps.some((s) => s.mode === "start" || s.mode === "wait"),
    );
    expect(splitJobs.length).toBeGreaterThan(0);

    for (const [where, steps] of splitJobs) {
      expect({ where, modes: steps.map((s) => s.mode) }).toEqual({
        where,
        modes: ["start", "wait"],
      });
      expect({
        where,
        services: normalizedServices(steps[1], services),
      }).toEqual({
        where,
        services: normalizedServices(steps[0], services),
      });
    }
  });

  // Three files have to agree on the sink's port and nothing else ties them together: the alias
  // the backend is started with, the port the container publishes, and the readiness check CI
  // blocks on. The e2e helper hardcodes it a fourth time, but that one is covered by the specs.
  it("agrees on the Metabase Track sink's port", () => {
    const [, port] =
      read("deps.edn").match(
        /"-Dmb\.metaplow\.url=http:\/\/localhost:(\d+)\//,
      ) ?? [];

    expect(port).toBeDefined();
    expect(read("metaplow", "docker-compose.yml")).toContain(
      `"${port}:${port}"`,
    );
    expect(
      read(".github", "actions", "e2e-prepare-containers", "action.yml"),
    ).toContain(`nc -z localhost ${port}`);
  });
});
