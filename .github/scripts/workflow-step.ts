import { readFileSync } from "fs";
import { join } from "path";

import { load } from "js-yaml";

type Step = { id?: string; run?: string };
type Workflow = { jobs?: Record<string, { steps?: Step[] } | undefined> };

/** The script of the step `id` of `job` in the workflow `file`, for a test to run. */
export const workflowStep = (file: string, job: string, id: string): string => {
  const path = join(__dirname, "..", "workflows", file);
  // js-yaml returns `unknown`; this is the slice of the workflow schema read here.
  const workflow = load(readFileSync(path, "utf8")) as Workflow;
  const step = workflow.jobs?.[job]?.steps?.find((step) => step.id === id);
  if (!step?.run) {
    throw new Error(`${file} has no ${id} step`);
  }
  return step.run;
};
