import { Loader } from "../../feedback/Loader";
import { FixedSizeIcon } from "../../icons/Icon";
import { Center } from "../../layout/Center";

import type { TestResultOutcome } from "./outcomes";

interface TestResultIndicatorProps {
  outcome: TestResultOutcome;
  size?: number;
}

/** Pair with visible text describing the outcome. */
export function TestResultIndicator({
  outcome,
  size = 16,
}: TestResultIndicatorProps) {
  if (outcome === "running") {
    return <Loader size={size} aria-hidden />;
  }
  if (outcome === "none" || outcome === "error") {
    return (
      <FixedSizeIcon
        name={outcome === "error" ? "warning_triangle_filled" : "clock"}
        c={outcome === "error" ? "feedback-warning-strong" : "text-secondary"}
        size={size}
        aria-hidden
      />
    );
  }
  return (
    <Center
      component="span"
      w={size}
      h={size}
      flex="none"
      bdrs="50%"
      aria-hidden
      bg={outcome === "passed" ? "feedback-positive" : "feedback-negative"}
    >
      <FixedSizeIcon
        name={outcome === "passed" ? "check" : "close"}
        c="core-white_constant"
        size={Math.round(size * 0.56)}
        aria-hidden
      />
    </Center>
  );
}
