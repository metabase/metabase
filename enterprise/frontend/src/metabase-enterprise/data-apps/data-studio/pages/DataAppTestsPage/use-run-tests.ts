import { useState } from "react";
import { useMountedState } from "react-use";

import {
  useRunCardTestMutation,
  useRunMeasureTestMutation,
  useRunSegmentTestMutation,
} from "metabase-enterprise/api";
import { getRunErrorMessage } from "metabase-enterprise/data-testing/utils";

import type { SavedTest } from "./types";

export function useRunTests(
  refreshCatalog: (type: SavedTest["type"]) => Promise<unknown>,
) {
  const [runCard] = useRunCardTestMutation();
  const [runSegment] = useRunSegmentTestMutation();
  const [runMeasure] = useRunMeasureTestMutation();
  const [active, setActive] = useState<SavedTest>();
  const [error, setError] = useState<string>();
  const isMounted = useMountedState();

  async function run(tests: SavedTest[]) {
    if (active) {
      return;
    }
    setError(undefined);
    const mutations = {
      card: runCard,
      segment: runSegment,
      measure: runMeasure,
    };
    for (const test of tests) {
      if (!isMounted()) {
        return;
      }
      if (!test.canRun || test.type === "action" || test.type === "transform") {
        continue;
      }
      setActive(test);
      try {
        await mutations[test.type](test.id).unwrap();
        if (isMounted()) {
          // Keep the previous result hidden until the invalidated catalog reloads.
          await refreshCatalog(test.type);
        }
      } catch (error) {
        setError(getRunErrorMessage(error));
        break;
      }
    }
    setActive(undefined);
  }
  return { active, error, run };
}
