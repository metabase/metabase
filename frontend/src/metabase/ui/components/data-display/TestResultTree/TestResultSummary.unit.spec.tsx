import { renderWithProviders, screen } from "__support__/ui";

import {
  TestResultSummary,
  type TestResultSummaryProps,
} from "./TestResultSummary";

type SetupOpts = TestResultSummaryProps;
function setup(props: SetupOpts) {
  renderWithProviders(<TestResultSummary {...props} />);
}

describe("TestResultSummary", () => {
  it("only shows 100% when all tests passed", () => {
    setup({
      outcomes: ["passed", "passed"],
      details: "Most recent run yesterday",
    });
    expect(screen.getByRole("status")).toHaveTextContent("All tests passed");
    expect(screen.getByText("100%")).toBeVisible();
    expect(screen.getByText("2 of 2 passed")).toBeVisible();
    expect(screen.getByText("Most recent run yesterday")).toBeVisible();
  });
  it("keeps an almost perfect pass rate below 100%", () => {
    const outcomes = Array.from({ length: 200 }, () => "passed" as const);
    setup({ outcomes: [...outcomes, "failed"] });
    expect(screen.getByRole("status")).toHaveTextContent("1 test failed");
    expect(screen.getByText("99%")).toBeVisible();
    expect(screen.getByText("200 of 201 passed")).toBeVisible();
  });
  it("counts every test, separating errors, running tests and missing results", () => {
    setup({
      outcomes: ["passed", "failed", "error", "running", "none"],
    });
    expect(screen.getByText("20%")).toBeVisible();
    expect(screen.getByText("1 of 5 passed")).toBeVisible();
    for (const label of ["Errors", "In progress", "No result"]) {
      expect(screen.getByText(label).nextElementSibling).toHaveTextContent("1");
    }
  });
  it.each([
    { outcomes: [], title: "No tests" },
    { outcomes: ["none"], title: "No results yet" },
    { outcomes: ["error"], title: "1 error" },
    { outcomes: ["passed", "running"], title: "Tests in progress" },
    { outcomes: ["passed", "none"], title: "Some tests haven’t run" },
    { outcomes: ["passed"], loading: true, title: "Loading…" },
    { outcomes: ["passed"], incomplete: true, title: "Results incomplete" },
  ] satisfies (SetupOpts & { title: string })[])(
    "shows $title without claiming success",
    ({ title, ...props }) => {
      setup(props);
      expect(screen.getByRole("status")).toHaveTextContent(title);
      expect(screen.queryByText("100%")).not.toBeInTheDocument();
    },
  );
});
