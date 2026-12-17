import { useEffect } from "react";

import { useLocation } from "metabase/router";

export function useScrollToExpectation() {
  const { hash } = useLocation();

  useEffect(() => {
    if (hash.startsWith("#expectation-")) {
      document
        .getElementById(hash.slice(1))
        ?.scrollIntoView({ block: "center" });
    }
  }, [hash]);
}
