import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupAdhocQueryMetadataEndpoint,
  setupDatabasesEndpoints,
  setupNativeQuerySnippetEndpoints,
  setupRereadSandboxSnapshotsEndpoint,
  setupTranslateSandboxQueryEndpoint,
} from "__support__/server-mocks";
import {
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
  waitFor,
  within,
} from "__support__/ui";
import * as Lib from "metabase-lib";
import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import type {
  DatasetQuery,
  RereadSandboxSnapshotsResponse,
  SandboxQuestion,
} from "metabase-types/api";
import {
  createMockCardQueryMetadata,
  createMockSandboxQuestion,
} from "metabase-types/api/mocks";
import {
  PEOPLE_ID,
  SAMPLE_DB_ID,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";

import type { SandboxQueryDraft } from "../../types";

import { SandboxSnapshots } from "./index";

const PEOPLE_QUERY = Lib.toJsQuery(
  Lib.createTestQuery(SAMPLE_PROVIDER, {
    stages: [{ source: { type: "table", id: PEOPLE_ID } }],
  }),
);

/** A query that reads the questions with `ids`. */
const createReadingQuery = (ids: number[]) =>
  Lib.createTestJsNativeQuery(SAMPLE_PROVIDER, {
    query: ids.map((id) => `SELECT * FROM {{#${id}}}`).join(" UNION ALL "),
    templateTags: Object.fromEntries(
      ids.map((id) => [
        `#${id}`,
        {
          id: `tag-${id}`,
          name: `#${id}`,
          "display-name": `#${id}`,
          type: "card" as const,
          "card-id": id,
        },
      ]),
    ),
  });

const UPPER = createMockSandboxQuestion({
  id: 11,
  name: "Orders by tier",
  source_question_id: 1,
  query: PEOPLE_QUERY,
  question_ids: [12],
  state: "current",
});

const LOWER = createMockSandboxQuestion({
  id: 12,
  name: "Price tiers",
  source_question_id: 2,
  query: PEOPLE_QUERY,
  state: "changed",
});

const ARCHIVED = createMockSandboxQuestion({
  id: 13,
  name: "Old customers",
  source_question_id: 3,
  query: PEOPLE_QUERY,
  state: "archived",
});

const DELETED = createMockSandboxQuestion({
  id: 14,
  name: "Lost customers",
  source_question_id: null,
  query: PEOPLE_QUERY,
  state: "deleted",
});

const UNREADABLE = createMockSandboxQuestion({
  id: 15,
  name: "Broken totals",
  source_question_id: 5,
  query: PEOPLE_QUERY,
  state: "changed",
  reread_error: {
    error_code: "missing-question",
    message: "Question 99 does not exist.",
  },
});

const OTHER_CHANGED = createMockSandboxQuestion({
  id: 16,
  name: "Regions",
  source_question_id: 6,
  query: PEOPLE_QUERY,
  state: "changed",
});

const UPPER_COPY = createMockSandboxQuestion({
  id: 21,
  name: "Orders by tier",
  source_question_id: 1,
  query: PEOPLE_QUERY,
  question_ids: [22],
});

const LOWER_COPY = createMockSandboxQuestion({
  id: 22,
  name: "Price tiers, renamed",
  source_question_id: 2,
  query: PEOPLE_QUERY,
  question_ids: [23],
});

const ADDED_COPY = createMockSandboxQuestion({
  id: 23,
  name: "Currencies",
  source_question_id: 7,
  query: PEOPLE_QUERY,
});

const REREAD_RESPONSE: RereadSandboxSnapshotsResponse = {
  questions: [LOWER_COPY, ADDED_COPY, UPPER_COPY],
  replacements: { "11": 21, "12": 22 },
  added: [23],
  dropped: [16],
  query: createReadingQuery([21, 15, 13]),
};

interface SetupOpts {
  snapshots?: SandboxQuestion[];
  query?: DatasetQuery;
  rereadResponse?: RereadSandboxSnapshotsResponse;
  rereadError?: string;
}

const setup = ({
  snapshots = [UPPER, LOWER],
  query = PEOPLE_QUERY,
  rereadResponse,
  rereadError,
}: SetupOpts = {}) => {
  mockGetBoundingClientRect();
  const database = createSampleDatabase();
  setupDatabasesEndpoints([database]);
  setupNativeQuerySnippetEndpoints();
  setupTranslateSandboxQueryEndpoint();
  setupAdhocQueryMetadataEndpoint(
    createMockCardQueryMetadata({ databases: [database] }),
  );
  if (rereadError != null) {
    fetchMock.post("path:/api/mt/gtap/reread", {
      status: 400,
      body: { message: rereadError },
    });
  } else if (rereadResponse != null) {
    setupRereadSandboxSnapshotsEndpoint(rereadResponse);
  }

  const onReread = jest.fn<void, [SandboxQueryDraft]>();

  renderWithProviders(
    <SandboxSnapshots
      databaseId={SAMPLE_DB_ID}
      query={query}
      snapshots={snapshots}
      onReread={onReread}
    />,
  );

  return { onReread };
};

const getRow = (name: string) => screen.getByRole("listitem", { name });

const getRereadRequests = async (): Promise<unknown[]> =>
  Promise.all(
    fetchMock.callHistory
      .calls("path:/api/mt/gtap/reread")
      .map((call) => call.request?.json()),
  );

const getConfirmation = () =>
  screen.findByRole("dialog", { name: "Re-read changed questions?" });

describe("SandboxSnapshots", () => {
  describe("the list", () => {
    it("should say that the group's view changes only after a re-read and a save", () => {
      setup({ snapshots: [UPPER, LOWER] });

      expect(
        screen.getByText(
          "This sandbox uses its own copies of these questions. Editing the originals doesn't change what this group sees until you re-read them and save your changes.",
        ),
      ).toBeInTheDocument();
    });

    it("should show each snapshot under the one that reads it, with its name, a link to its source question, and its state", () => {
      setup({ snapshots: [UPPER, LOWER, ARCHIVED, DELETED] });

      expect(
        screen
          .getAllByRole("listitem")
          .map((row) => [
            row.getAttribute("aria-label"),
            row.getAttribute("aria-level"),
          ]),
      ).toEqual([
        ["Orders by tier", "1"],
        ["Price tiers", "2"],
        ["Old customers", "1"],
        ["Lost customers", "1"],
      ]);

      expect(
        within(getRow("Orders by tier")).getByRole("link", {
          name: "Orders by tier",
        }),
      ).toHaveAttribute("href", "/question/1");
      expect(
        within(getRow("Price tiers")).getByRole("link", {
          name: "Price tiers",
        }),
      ).toHaveAttribute("href", "/question/2");

      expect(
        within(getRow("Orders by tier")).queryByText(/original/i),
      ).not.toBeInTheDocument();
      expect(
        within(getRow("Price tiers")).getByText("Original has changed"),
      ).toBeInTheDocument();
      expect(
        within(getRow("Old customers")).getByText("Original was archived"),
      ).toBeInTheDocument();
      expect(
        within(getRow("Lost customers")).getByText("Original was deleted"),
      ).toBeInTheDocument();
    });

    it("should link no original, and offer no re-read, for a snapshot whose source question is archived or deleted", () => {
      setup({ snapshots: [ARCHIVED, DELETED] });

      for (const name of ["Old customers", "Lost customers"]) {
        const row = getRow(name);
        expect(within(row).getByText(name)).toBeInTheDocument();
        expect(within(row).queryByRole("link")).not.toBeInTheDocument();
        expect(
          within(row).queryByRole("button", { name: "Re-read" }),
        ).not.toBeInTheDocument();
      }
      expect(
        screen.getByRole("button", { name: /Re-read changed questions \(0\)/ }),
      ).toBeDisabled();
    });

    it("should say why a changed snapshot cannot be re-read now, and offer no re-read for it", () => {
      setup({ snapshots: [UNREADABLE] });

      const row = getRow("Broken totals");
      expect(within(row).getByText("Original has changed")).toBeInTheDocument();
      expect(
        within(row).getByText(/Question 99 does not exist\./),
      ).toBeInTheDocument();
      expect(
        within(row).queryByRole("button", { name: "Re-read" }),
      ).not.toBeInTheDocument();
      expect(
        screen.getByRole("button", { name: /Re-read changed questions \(0\)/ }),
      ).toBeDisabled();
    });

    it("should show nothing for a query that reads no snapshot", () => {
      setup({ snapshots: [] });

      expect(screen.queryByRole("list")).not.toBeInTheDocument();
      expect(
        screen.queryByRole("button", { name: /Re-read/ }),
      ).not.toBeInTheDocument();
    });
  });

  describe("viewing a snapshot's query", () => {
    it("should show the query read-only, and hide it again", async () => {
      setup();
      const row = getRow("Price tiers");

      expect(
        within(row).queryByTestId("sandbox-query-preview"),
      ).not.toBeInTheDocument();

      await userEvent.click(
        within(row).getByRole("button", { name: "View query" }),
      );

      const preview = await within(row).findByTestId("sandbox-query-preview");
      expect(await within(preview).findByText("People")).toBeInTheDocument();
      expect(
        fetchMock.callHistory
          .calls("path:/api/mt/gtap/translate")
          .map((call) => JSON.parse(String(call.options.body))),
      ).toEqual([
        {
          query: PEOPLE_QUERY,
          snapshot_ids: [UPPER.id, LOWER.id],
          to: "originals",
        },
      ]);
      expect(
        within(getRow("Orders by tier")).queryByTestId("sandbox-query-preview"),
      ).not.toBeInTheDocument();
      expect(
        within(row).queryByRole("button", { name: /edit/i }),
      ).not.toBeInTheDocument();
      // A read-only notebook offers no way to add a step.
      expect(within(preview).queryByText("Filter")).not.toBeInTheDocument();

      await userEvent.click(
        within(row).getByRole("button", { name: "Hide query" }),
      );

      expect(
        within(row).queryByTestId("sandbox-query-preview"),
      ).not.toBeInTheDocument();
    });
  });

  describe("re-read", () => {
    it("should re-read every changed snapshot that can be re-read, after a confirmation that lists what is added and dropped", async () => {
      const { onReread } = setup({
        snapshots: [UPPER, LOWER, OTHER_CHANGED, UNREADABLE, ARCHIVED],
        rereadResponse: REREAD_RESPONSE,
      });

      await userEvent.click(
        screen.getByRole("button", { name: /Re-read changed questions \(2\)/ }),
      );

      const confirmation = await getConfirmation();
      expect(await getRereadRequests()).toEqual([
        { query: PEOPLE_QUERY, snapshot_ids: [12, 16] },
      ]);

      const reread = await within(confirmation).findByRole("list", {
        name: "Questions to re-read",
      });
      expect(
        within(reread)
          .getAllByRole("listitem")
          .map((item) => item.textContent),
      ).toEqual(["Price tiers", "Regions"]);
      expect(
        within(within(confirmation).getByRole("list", { name: "Copies added" }))
          .getAllByRole("listitem")
          .map((item) => item.textContent),
      ).toEqual(["Currencies"]);
      expect(
        within(
          within(confirmation).getByRole("list", { name: "Copies dropped" }),
        )
          .getAllByRole("listitem")
          .map((item) => item.textContent),
      ).toEqual(["Regions"]);
      expect(onReread).not.toHaveBeenCalled();

      await userEvent.click(
        within(confirmation).getByRole("button", { name: "Re-read" }),
      );

      expect(onReread).toHaveBeenCalledTimes(1);
      const [{ query, questions }] = onReread.mock.calls[0];
      expect(query).toEqual(REREAD_RESPONSE.query);
      expect(questions.map((question) => question.id)).toEqual([
        15, 13, 22, 23, 21,
      ]);
      await waitFor(() =>
        expect(screen.queryByRole("dialog")).not.toBeInTheDocument(),
      );
    });

    it("should re-read one snapshot from its own button", async () => {
      const { onReread } = setup({
        snapshots: [UPPER, LOWER, OTHER_CHANGED],
        rereadResponse: {
          ...REREAD_RESPONSE,
          dropped: [],
          query: createReadingQuery([21, 16]),
        },
      });

      await userEvent.click(
        within(getRow("Price tiers")).getByRole("button", { name: "Re-read" }),
      );

      const confirmation = await getConfirmation();
      expect(await getRereadRequests()).toEqual([
        { query: PEOPLE_QUERY, snapshot_ids: [12] },
      ]);
      const reread = await within(confirmation).findByRole("list", {
        name: "Questions to re-read",
      });
      expect(
        within(reread)
          .getAllByRole("listitem")
          .map((item) => item.textContent),
      ).toEqual(["Price tiers"]);
      expect(
        within(
          within(confirmation).getByRole("list", {
            name: "Not re-read, but changed to use the fresh copies",
          }),
        )
          .getAllByRole("listitem")
          .map((item) => item.textContent),
      ).toEqual(["Orders by tier"]);
      expect(
        within(confirmation).queryByRole("list", {
          name: "Also re-read, because the questions above use them",
        }),
      ).not.toBeInTheDocument();
      expect(
        within(confirmation).getByRole("list", { name: "Copies added" }),
      ).toHaveTextContent("Currencies");
      expect(
        within(confirmation).queryByRole("list", { name: "Copies dropped" }),
      ).not.toBeInTheDocument();

      await userEvent.click(
        within(confirmation).getByRole("button", { name: "Re-read" }),
      );

      expect(onReread).toHaveBeenCalledTimes(1);
      expect(
        onReread.mock.calls[0][0].questions.map((question) => question.id),
      ).toEqual([16, 22, 23, 21]);
    });

    it("should list the copies that a re-read question reads as re-read too", async () => {
      setup({
        snapshots: [{ ...UPPER, state: "changed" }, LOWER],
        rereadResponse: { ...REREAD_RESPONSE, dropped: [] },
      });

      await userEvent.click(
        within(getRow("Orders by tier")).getByRole("button", {
          name: "Re-read",
        }),
      );

      const confirmation = await getConfirmation();
      expect(
        await within(confirmation).findByRole("list", {
          name: "Also re-read, because the questions above use them",
        }),
      ).toHaveTextContent("Price tiers");
      expect(
        within(confirmation).queryByRole("list", {
          name: "Not re-read, but changed to use the fresh copies",
        }),
      ).not.toBeInTheDocument();
    });

    it("should change nothing when the confirmation is cancelled", async () => {
      const { onReread } = setup({ rereadResponse: REREAD_RESPONSE });

      await userEvent.click(
        within(getRow("Price tiers")).getByRole("button", { name: "Re-read" }),
      );
      const confirmation = await getConfirmation();
      await within(confirmation).findByRole("list", {
        name: "Questions to re-read",
      });
      await userEvent.click(
        within(confirmation).getByRole("button", { name: "Cancel" }),
      );

      await waitFor(() =>
        expect(screen.queryByRole("dialog")).not.toBeInTheDocument(),
      );
      expect(onReread).not.toHaveBeenCalled();
      expect(getRow("Price tiers")).toBeInTheDocument();
    });

    it("should show why the questions could not be copied, and offer no confirm", async () => {
      const { onReread } = setup({
        rereadError: "The question reads a deleted question.",
      });

      await userEvent.click(
        within(getRow("Price tiers")).getByRole("button", { name: "Re-read" }),
      );
      const confirmation = await getConfirmation();

      expect(
        await within(confirmation).findByText(
          "The question reads a deleted question.",
        ),
      ).toBeInTheDocument();
      expect(
        within(confirmation).queryByRole("button", { name: "Re-read" }),
      ).not.toBeInTheDocument();
      expect(onReread).not.toHaveBeenCalled();
    });
  });
});
