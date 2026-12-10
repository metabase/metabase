import fetchMock from "fetch-mock";

import { renderWithProviders, screen } from "__support__/ui";
import * as Lib from "metabase-lib";
import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";

import { RunQueryTransformContext } from "../../run-query-transform";

import { NativeQueryPreview } from "./NativeQueryPreview";

const createQuery = (sql: string) =>
  Lib.createTestNativeQuery(SAMPLE_PROVIDER, { query: sql });

const getCompiledSql = () =>
  fetchMock.callHistory
    .calls("path:/api/dataset/native")
    .map((call) =>
      Lib.rawNativeQuery(
        Lib.fromJsQuery(SAMPLE_PROVIDER, JSON.parse(String(call.options.body))),
      ),
    );

describe("NativeQueryPreview", () => {
  beforeEach(() => {
    fetchMock.post("path:/api/dataset/native", { query: "SELECT 1" });
  });

  it("should compile the query it is given", async () => {
    renderWithProviders(<NativeQueryPreview query={createQuery("SHOWN")} />);

    await screen.findByText(/SELECT/);

    expect(getCompiledSql()).toEqual(["SHOWN"]);
  });

  it("should compile the query that the host runs in place of the shown one", async () => {
    renderWithProviders(
      <RunQueryTransformContext.Provider
        value={async () => Lib.toJsQuery(createQuery("RUN"))}
      >
        <NativeQueryPreview query={createQuery("SHOWN")} />
      </RunQueryTransformContext.Provider>,
    );

    await screen.findByText(/SELECT/);

    expect(getCompiledSql()).toEqual(["RUN"]);
  });

  it("should show why the host cannot give the query to run", async () => {
    renderWithProviders(
      <RunQueryTransformContext.Provider
        value={() => Promise.reject(new Error("Question 1 does not exist."))}
      >
        <NativeQueryPreview query={createQuery("SHOWN")} />
      </RunQueryTransformContext.Provider>,
    );

    expect(
      await screen.findByText("Question 1 does not exist."),
    ).toBeInTheDocument();
    expect(getCompiledSql()).toEqual([]);
  });
});
