import { utf8_to_b64url } from "metabase/utils/encoding";
import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";

import { ORDERS_EVENT_TABLE, createJsHabitAnalysis } from "./test-utils";
import { decodeAnalysis, encodeAnalysis } from "./url-state";

describe("url state", () => {
  it("round-trips an analysis", () => {
    const analysis = createJsHabitAnalysis(
      ORDERS_EVENT_TABLE,
      SAMPLE_PROVIDER,
      {
        granularity: "week",
        date_range: "past30days",
      },
    );

    expect(decodeAnalysis(encodeAnalysis(analysis))).toEqual(analysis);
  });

  it("round-trips non-ASCII text", () => {
    const analysis = createJsHabitAnalysis(
      ORDERS_EVENT_TABLE,
      SAMPLE_PROVIDER,
      {
        "display.settings": { "graph.x_axis.title_text": "Événements · 事件" },
      },
    );

    expect(decodeAnalysis(encodeAnalysis(analysis))).toEqual(analysis);
  });

  it("ignores a hash that isn't an analysis", () => {
    expect(decodeAnalysis("")).toBeNull();
    expect(decodeAnalysis("not base64 json")).toBeNull();
    expect(decodeAnalysis(utf8_to_b64url("null"))).toBeNull();
    expect(decodeAnalysis(utf8_to_b64url("[1, 2]"))).toBeNull();
    expect(
      decodeAnalysis(utf8_to_b64url(JSON.stringify({ granularity: "week" }))),
    ).toBeNull();
  });
});
