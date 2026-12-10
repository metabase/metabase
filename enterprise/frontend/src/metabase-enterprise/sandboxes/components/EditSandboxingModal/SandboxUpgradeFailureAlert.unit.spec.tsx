import userEvent from "@testing-library/user-event";

import { renderWithProviders, screen } from "__support__/ui";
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

interface SetupOpts {
  failure?: SandboxUpgradeFailure;
  hasRemappings?: boolean;
}

const setup = ({ failure, hasRemappings = false }: SetupOpts = {}) => {
  const onCopyAgain = jest.fn<void, [SandboxSourceQuestion]>();
  renderWithProviders(
    <SandboxUpgradeFailureAlert
      failure={failure}
      hasRemappings={hasRemappings}
      isCopying={false}
      onCopyAgain={onCopyAgain}
    />,
  );
  return { onCopyAgain };
};

describe("SandboxUpgradeFailureAlert", () => {
  it.each<[SandboxUpgradeFailure, string]>([
    [
      { ...BASE, reason: "missing-question", card_id: 12 },
      "The question reads question 12, which no longer exists.",
    ],
    [
      { ...BASE, reason: "circular-reference", card_ids: [3, 4] },
      "These questions read each other in a circle: 3, 4.",
    ],
    [
      { ...BASE, reason: "missing-snippet", tag_name: "snippet: gone" },
      "The question’s SQL uses {{snippet: gone}}, and that snippet no longer exists.",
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
      "The question’s SQL, or the SQL of a snippet it uses, has variables or optional clauses that can’t be read.",
    ],
    [
      { ...BASE, reason: "snippet-changes-template" },
      "A snippet changes the question’s variables or optional clauses when its SQL is put in place of its tag, through a comment or “]]” in its text.",
    ],
    [
      { ...BASE, reason: "invalid-segment-or-measure" },
      "The question uses a segment or a measure that can’t be copied into its query.",
    ],
    [
      { ...BASE, reason: "column-types-mismatch" },
      "The question returns a column whose type differs from the type of the table’s column of the same name.",
    ],
    [
      { ...BASE, reason: "other-database" },
      "The question queries a database other than the table’s.",
    ],
    [
      { ...BASE, reason: "unexpected-error" },
      "An unexpected error stopped the copy.",
    ],
  ])("should say why the upgrade failed: %j", (failure, sentence) => {
    setup({ failure });

    expect(
      screen.getByText(`The question was “People in my state”. ${sentence}`),
    ).toBeInTheDocument();
    expect(
      screen.getByText("Error details: stored message"),
    ).toBeInTheDocument();
  });

  it("should offer all three repairs while the question the sandbox used exists", async () => {
    const { onCopyAgain } = setup({ failure: BASE });

    expect(
      screen.getByText(
        "To repair this sandbox, fix “People in my state” and copy it again, write a new query with “New query”, or choose “Filter by a column in the table”.",
      ),
    ).toBeInTheDocument();
    await userEvent.click(
      screen.getByRole("button", { name: "Copy “People in my state” again" }),
    );

    expect(onCopyAgain).toHaveBeenCalledTimes(1);
    expect(onCopyAgain).toHaveBeenCalledWith(SOURCE_QUESTION);
  });

  it("should offer a new query or a column filter once the question the sandbox used is deleted", () => {
    setup({ failure: { ...BASE, source_question: null } });

    expect(
      screen.getByText(
        "The question has since been deleted. An unexpected error stopped the copy.",
      ),
    ).toBeInTheDocument();
    expect(
      screen.getByText(
        "To repair this sandbox, write a new query with “New query”, or choose “Filter by a column in the table”.",
      ),
    ).toBeInTheDocument();
    expect(
      screen.queryByRole("button", { name: /Copy/ }),
    ).not.toBeInTheDocument();
  });

  it("should say what each repair does to the attribute remappings", () => {
    setup({ failure: BASE, hasRemappings: true });

    expect(
      screen.getByText(
        "Copying the question again keeps this sandbox’s attribute remappings. A new query starts without them.",
      ),
    ).toBeInTheDocument();
  });

  it("should say that the sandbox needs a query while the reason loads", () => {
    setup();

    expect(screen.getByText("This sandbox needs a query")).toBeInTheDocument();
    expect(screen.queryByText(/Error details/)).not.toBeInTheDocument();
  });

  it("should name a query or a column filter as what lets the group query the table again", () => {
    setup();

    expect(
      screen.getByText(
        "Sandboxes now keep their own copies of the questions they use. The upgrade couldn’t copy the question this sandbox used, so the sandbox has no query. This group can’t query this table until you give the sandbox a query or a column filter and save your changes.",
      ),
    ).toBeInTheDocument();
  });
});
