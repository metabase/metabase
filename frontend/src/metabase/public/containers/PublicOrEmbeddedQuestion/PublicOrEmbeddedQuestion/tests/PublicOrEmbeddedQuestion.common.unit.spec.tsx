import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { setupLastDownloadFormatEndpoints } from "__support__/server-mocks";
import { screen, waitForLoaderToBeRemoved } from "__support__/ui";
import {
  createMockColumn,
  createMockParameter,
} from "metabase-types/api/mocks";
import { PRODUCTS } from "metabase-types/api/mocks/presets";

import { type SetupOpts, setup } from "./setup";

const FAKE_UUID = "123456";

const QUESTION_NAME = "Public question";

function setupCommon(opts?: Partial<SetupOpts>) {
  return setup({
    ...opts,
    questionName: QUESTION_NAME,
    uuid: FAKE_UUID,
  });
}

describe("PublicOrEmbeddedQuestion", () => {
  beforeEach(() => {
    setupLastDownloadFormatEndpoints();
  });

  it("fetches the goal source results of the question from its public goal values route", async () => {
    fetchMock.get(`path:/api/public/card/${FAKE_UUID}/goal-values`, {});

    await setupCommon({
      card: {
        display: "progress",
        visualization_settings: {
          "progress.goal": { type: "card", id: 9, column: "goal" },
        },
      },
    });

    expect(
      fetchMock.callHistory.calls(
        `path:/api/public/card/${FAKE_UUID}/goal-values`,
      ),
    ).toHaveLength(1);
    expect(
      fetchMock.callHistory.calls("path:/api/dynamic-goal/values"),
    ).toHaveLength(0);
  });

  it("should render data", async () => {
    await setupCommon();
    expect(await screen.findByText("John W.")).toBeInTheDocument();
    expect(screen.queryByTestId("small-multiples")).not.toBeInTheDocument();
  });

  it("should render a chart per group for a question with small multiples", async () => {
    await setupCommon({
      card: {
        display: "bar",
        visualization_settings: {
          "graph.dimensions": ["NAME"],
          "graph.metrics": ["COUNT"],
          "small_multiples.column": "NAME",
        },
      },
      data: {
        cols: [
          createMockColumn({ name: "NAME", base_type: "type/Text" }),
          createMockColumn({ name: "COUNT", base_type: "type/Integer" }),
        ],
        rows: [["John W.", 3]],
      },
    });

    expect(await screen.findByTestId("small-multiples")).toBeInTheDocument();
  });

  it("should update card settings when visualization component changes them (metabase#37429)", async () => {
    await setupCommon();

    await userEvent.click(
      await screen.findByRole("button", {
        name: /update settings/i,
      }),
    );

    await waitForLoaderToBeRemoved();

    expect(screen.getByTestId("settings")).toHaveTextContent(
      JSON.stringify({ foo: "bar" }),
    );
  });

  it("should show the card's parameters and run the query with their values from the URL", async () => {
    const parameter = createMockParameter({
      id: "category-id",
      name: "Category",
      slug: "category",
      type: "string/=",
      target: ["dimension", ["field", PRODUCTS.CATEGORY, null]],
    });
    await setupCommon({
      card: { parameters: [parameter] },
      search: { category: "Gizmo" },
    });

    const widget = await screen.findByTestId("parameter-widget");
    expect(widget).toHaveTextContent("Category");
    expect(widget).toHaveTextContent("Gizmo");

    const queryUrl = fetchMock.callHistory.lastCall(
      `path:/api/public/card/${FAKE_UUID}/query`,
    )?.url;
    const parameters = new URL(String(queryUrl)).searchParams.get("parameters");
    expect(JSON.parse(String(parameters))).toEqual([
      { id: "category-id", value: ["Gizmo"] },
    ]);
  });
});
