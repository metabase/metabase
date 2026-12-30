import userEvent from "@testing-library/user-event";

import { renderWithProviders, screen, within } from "__support__/ui";
import type {
  SandboxSourceQuestion,
  SandboxUpgradeFailure,
} from "metabase-types/api";
import { createMockSandboxUpgradeFailure } from "metabase-types/api/mocks";

import { SandboxUpgradeFailureAlert } from "./SandboxUpgradeFailureAlert";

const SOURCE_QUESTION = { id: 7, name: "People in my state" };
const BASE = createMockSandboxUpgradeFailure({
  message: "stored message",
  source_question: SOURCE_QUESTION,
});

const COPY_REPAIR =
  "Edit People in my state to fix the problem, then copy it again.";
const NEW_QUERY_REPAIR = "Write a new query with New query.";
const COLUMN_FILTER_REPAIR =
  "Choose Filter by a column in the table. The group will see every column in the table, including any the question left out.";

interface SetupOpts {
  failure?: SandboxUpgradeFailure;
  failureError?: string;
  isLoadingFailure?: boolean;
  isCopying?: boolean;
}

const setup = ({
  failure,
  failureError,
  isLoadingFailure,
  isCopying = false,
}: SetupOpts = {}) => {
  const onCopyAgain = jest.fn<void, [SandboxSourceQuestion]>();
  renderWithProviders(
    <SandboxUpgradeFailureAlert
      failure={failure}
      failureError={failureError}
      isLoadingFailure={isLoadingFailure}
      isCopying={isCopying}
      onCopyAgain={onCopyAgain}
    />,
  );
  return { onCopyAgain };
};

const getRepairs = () =>
  screen.getAllByRole("listitem").map((item) => item.textContent);

describe("SandboxUpgradeFailureAlert", () => {
  it.each<[SandboxUpgradeFailure, string]>([
    [
      { ...BASE, reason: "missing-question", card_id: 12 },
      "It reads question 12, which no longer exists.",
    ],
    [
      { ...BASE, reason: "circular-reference", card_ids: [3, 4] },
      "These questions read each other in a circle: 3, 4.",
    ],
    [
      { ...BASE, reason: "missing-snippet", tag_name: "snippet: gone" },
      "Its SQL uses {{snippet: gone}}, and that snippet no longer exists.",
    ],
    [
      {
        ...BASE,
        reason: "circular-snippet",
        tag_name: "snippet: loop",
        snippet_id: 5,
      },
      "The snippet {{snippet: loop}} includes itself.",
    ],
    [
      { ...BASE, reason: "undefined-card-tag", tag_name: "#9-orders" },
      "A snippet refers to a question with {{#9-orders}}, and the question’s own SQL has no such reference.",
    ],
    [
      { ...BASE, reason: "malformed-template" },
      "Its SQL, or the SQL of a snippet it uses, has variables or optional clauses that can’t be read.",
    ],
    [
      { ...BASE, reason: "snippet-changes-template" },
      "A snippet changes the question’s variables or optional clauses when its SQL is put in place of its tag, through a comment or “]]” in its text.",
    ],
    [
      { ...BASE, reason: "invalid-segment-or-measure" },
      "It uses a segment or a measure that can’t be copied into its query.",
    ],
    [
      { ...BASE, reason: "column-types-mismatch" },
      "It returns a column whose type differs from the type of the table’s column of the same name.",
    ],
    [
      { ...BASE, reason: "other-database" },
      "It queries a database other than the table’s.",
    ],
    [
      { ...BASE, reason: "unexpected-error" },
      "An unexpected error stopped the copy.",
    ],
  ])("should say why the upgrade failed: %j", (failure, sentence) => {
    setup({ failure });

    expect(screen.getByRole("alert")).toHaveTextContent(
      `The question was People in my state. ${sentence}`,
    );
  });

  it("should show the raw error message only once the error details are opened", async () => {
    setup({ failure: BASE });
    const toggle = screen.getByRole("button", { name: "Error details" });

    expect(toggle).toHaveAttribute("aria-expanded", "false");
    expect(screen.queryByText("stored message")).not.toBeInTheDocument();

    await userEvent.click(toggle);

    expect(toggle).toHaveAttribute("aria-expanded", "true");
    expect(screen.getByText("stored message")).toBeInTheDocument();
  });

  it("should offer all three repairs while the question the sandbox used exists", async () => {
    const { onCopyAgain } = setup({ failure: BASE });

    expect(getRepairs()).toEqual([
      COPY_REPAIR,
      NEW_QUERY_REPAIR,
      COLUMN_FILTER_REPAIR,
    ]);
    await userEvent.click(
      screen.getByRole("button", { name: "copy it again" }),
    );

    expect(onCopyAgain).toHaveBeenCalledTimes(1);
    expect(onCopyAgain).toHaveBeenCalledWith(SOURCE_QUESTION);
  });

  it("should open the question in a new tab from both of its links", () => {
    setup({ failure: BASE });

    const links = screen.getAllByRole("link", { name: "People in my state" });
    expect(links).toHaveLength(2);
    links.forEach((link) => {
      expect(link).toHaveAttribute("href", "/question/7-people-in-my-state");
      expect(link).toHaveAttribute("target", "_blank");
    });
  });

  it("should disable the copy and show a loader while the question is copied", () => {
    setup({ failure: BASE, isCopying: true });

    const copyButton = screen.getByRole("button", { name: /copy it again/ });
    expect(copyButton).toBeDisabled();
    expect(
      within(copyButton).getByTestId("loading-indicator"),
    ).toBeInTheDocument();
  });

  it("should offer a new query or a column filter once the question the sandbox used is deleted", () => {
    setup({ failure: { ...BASE, source_question: null } });

    expect(
      screen.getByText(
        "The question has since been deleted. An unexpected error stopped the copy.",
      ),
    ).toBeInTheDocument();
    expect(getRepairs()).toEqual([NEW_QUERY_REPAIR, COLUMN_FILTER_REPAIR]);
  });

  it("should offer the repairs that need no question when the reason can't be loaded", () => {
    setup({ failureError: "The failure could not be read." });

    expect(
      screen.getByText("We couldn’t load the reason the copy failed."),
    ).toBeInTheDocument();
    expect(
      screen.getByText("The failure could not be read."),
    ).toBeInTheDocument();
    expect(getRepairs()).toEqual([NEW_QUERY_REPAIR, COLUMN_FILTER_REPAIR]);
  });

  it("should say that the sandbox needs a repair, and offer none yet, while the reason loads", () => {
    setup({ isLoadingFailure: true });

    expect(screen.getByText("This sandbox needs a query")).toBeInTheDocument();
    expect(
      screen.getByText(
        "Sandboxes now keep their own copies of the questions they use. During the upgrade, we couldn’t copy the question this sandbox was based on, so this group can’t view this table until you repair the sandbox.",
      ),
    ).toBeInTheDocument();
    expect(screen.getByTestId("loading-indicator")).toBeInTheDocument();
    expect(screen.queryByRole("listitem")).not.toBeInTheDocument();
    expect(screen.queryByText("Error details")).not.toBeInTheDocument();
  });
});
