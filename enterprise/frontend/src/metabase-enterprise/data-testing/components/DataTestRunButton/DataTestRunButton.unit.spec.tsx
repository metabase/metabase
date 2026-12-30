import userEvent from "@testing-library/user-event";

import { renderWithProviders, screen } from "__support__/ui";
import type { TransformTest } from "metabase-types/api";
import {
  createMockDataTestRun,
  createMockTransformTest,
} from "metabase-types/api/mocks";

import { DataTestRunButton } from "./DataTestRunButton";

type SetupOpts = {
  test: TransformTest;
  readOnly?: boolean;
};

function setup({ test, readOnly = false }: SetupOpts) {
  return renderWithProviders(
    <DataTestRunButton
      testType="transform"
      test={test}
      readOnly={readOnly}
      triggeredFrom="test_overview"
    />,
  );
}

describe("DataTestRunButton", () => {
  it("offers to run a test again when it re-renders with the same last run", () => {
    const test = createMockTransformTest({
      last_run: createMockDataTestRun({ status: "passed" }),
    });
    const { rerender } = setup({ test });

    rerender(
      <DataTestRunButton
        testType="transform"
        test={test}
        readOnly={false}
        triggeredFrom="test_overview"
      />,
    );

    expect(screen.getByRole("button", { name: /Run now/ })).toBeEnabled();
    expect(
      screen.queryByRole("button", { name: /Ran successfully/ }),
    ).not.toBeInTheDocument();
  });

  it("says why running a test whose database refuses every run is disabled", async () => {
    setup({
      readOnly: true,
      test: createMockTransformTest({
        database_refusal: {
          message:
            "Data tests are not available on databases that use database routing.",
          error_code: "transform-test.routing-database",
          database_id: 1,
        },
      }),
    });

    const button = screen.getByRole("button", { name: /Run now/ });
    expect(button).toBeDisabled();

    await userEvent.hover(button);
    expect(
      await screen.findByRole("tooltip", {
        name: "Data tests are not available on databases that use database routing.",
      }),
    ).toBeInTheDocument();
  });
});
