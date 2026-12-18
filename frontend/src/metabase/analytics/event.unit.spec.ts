import * as Snowplow from "@snowplow/browser-tracker";

import { isValidIgluEvent } from "__support__/iglu";
import { mockSettings } from "__support__/settings";
import type { SchemaEventMap } from "metabase-types/analytics";

import { trackSchemaEvent } from "./event";

jest.mock("@snowplow/browser-tracker", () => ({
  trackSelfDescribingEvent: jest.fn(),
}));

function getSentPayload() {
  const trackSelfDescribingEvent = jest.mocked(
    Snowplow.trackSelfDescribingEvent,
  );
  expect(trackSelfDescribingEvent).toHaveBeenCalledTimes(1);
  const [{ event }] = trackSelfDescribingEvent.mock.calls[0];
  return event;
}

describe("trackSchemaEvent", () => {
  beforeEach(() => {
    jest.mocked(Snowplow.trackSelfDescribingEvent).mockClear();
    mockSettings({
      "anon-tracking-enabled": true,
      "snowplow-enabled": true,
      "metaplow-tracking-enabled": false,
    });
  });

  it.each<SchemaEventMap["question"]>([
    {
      event: "column_extract_via_shortcut",
      custom_expressions_used: ["get-hour"],
      database_id: 1,
      question_id: 0,
    },
    {
      event: "column_combine_via_shortcut",
      custom_expressions_used: ["concat"],
      database_id: 1,
      question_id: 0,
    },
    {
      event: "turn_into_model_clicked",
      question_id: 7,
    },
  ])(
    "should send the $event event to Snowplow as valid self-describing JSON",
    (event) => {
      trackSchemaEvent("question", event);

      const payload = getSentPayload();
      expect(payload.data).toEqual(event);

      expect(isValidIgluEvent(payload)).toBe(true);
    },
  );

  it("should not send events when tracking is disabled", () => {
    mockSettings({
      "anon-tracking-enabled": false,
      "snowplow-enabled": true,
    });

    trackSchemaEvent("question", {
      event: "column_extract_via_shortcut",
      custom_expressions_used: ["get-hour"],
      database_id: 1,
      question_id: 0,
    });

    expect(Snowplow.trackSelfDescribingEvent).not.toHaveBeenCalled();
  });
});
