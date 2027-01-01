import { configureStore } from "@reduxjs/toolkit";

import { setupBasename } from "__support__/basename";
import { render } from "__support__/ui";
import { metabotReducer } from "metabase/metabot/state";
import { RouterProviderMemory, createLocationMirror } from "metabase/router";

import { conversationIdForAgent, createTestMetabotState } from "./utils";

interface SetupOpts {
  basename: string;
  path: string;
}

const setup = ({ basename, path }: SetupOpts) => {
  const store = configureStore({
    reducer: { metabot: metabotReducer },
    preloadedState: { metabot: createTestMetabotState() },
  });
  const seededAskConversationId = conversationIdForAgent(store, "ask");

  render(
    <RouterProviderMemory
      routes={[{ path: "*", element: <div /> }]}
      initialRoute={`${basename}${path}`}
      basename={basename || undefined}
      onLocationChange={createLocationMirror(store.dispatch)}
    />,
  );

  return { store, seededAskConversationId };
};

describe.each(["", "/metabase"])(
  "full-page Metabot routing (basename %j)",
  (basename) => {
    setupBasename(basename);

    it("attaches the ask agent to the conversation in the URL", () => {
      const { store } = setup({
        basename,
        path: "/metabot/conversation/convo-from-url",
      });

      expect(conversationIdForAgent(store, "ask")).toBe("convo-from-url");
    });

    it("starts a fresh ask conversation on the ask route", () => {
      const { store, seededAskConversationId } = setup({
        basename,
        path: "/question/ask",
      });

      expect(conversationIdForAgent(store, "ask")).not.toBe(
        seededAskConversationId,
      );
    });
  },
);
