import userEvent from "@testing-library/user-event";
import { Suspense, startTransition, useState } from "react";

import { render, screen } from "__support__/ui";
import { defer } from "metabase/utils/promise";

import { useAutoAdvanceStep } from "./use-auto-advance-step";

const STEP_IDS = ["first", "second", "third"];
const FIRST_COMPLETE = { first: true };
const NONE_COMPLETE = {};

it("uses the committed step when completion interrupts a suspended step selection", async () => {
  const pending = defer<void>();
  function PendingStep(): never {
    throw pending.promise;
  }

  function Stepper({
    preview,
    completedSteps,
  }: {
    preview: boolean;
    completedSteps: Record<string, boolean>;
  }) {
    const [activeStep, setActiveStep] = useState<string | null>("first");
    useAutoAdvanceStep({
      stepIds: STEP_IDS,
      completedSteps,
      activeStep: preview ? "third" : activeStep,
      setActiveStep,
    });
    return (
      <>{preview ? <PendingStep /> : <div>Active step: {activeStep}</div>}</>
    );
  }

  function Harness() {
    const [preview, setPreview] = useState(false);
    const [completed, setCompleted] = useState(false);
    return (
      <>
        <button onClick={() => startTransition(() => setPreview(true))}>
          Preview third step
        </button>
        <button onClick={() => setCompleted(true)}>Complete first step</button>
        <Suspense fallback={<div>Loading step preview</div>}>
          <Stepper
            preview={preview && !completed}
            completedSteps={completed ? FIRST_COMPLETE : NONE_COMPLETE}
          />
        </Suspense>
      </>
    );
  }

  render(<Harness />);
  await userEvent.click(
    screen.getByRole("button", { name: "Preview third step" }),
  );
  expect(screen.getByText("Active step: first")).toBeVisible();
  await userEvent.click(
    screen.getByRole("button", { name: "Complete first step" }),
  );
  expect(screen.getByText("Active step: second")).toBeVisible();
  expect(screen.queryByText("Active step: third")).not.toBeInTheDocument();
});
