import type { DocumentsState } from "metabase/redux/store/documents";
import type { VisualizationSettings } from "metabase-types/api";
import { createMockCard } from "metabase-types/api/mocks";

import {
  addDraftCards,
  documentsReducer,
  initialState,
  replaceVizSettings,
  updateVizSettings,
} from "./documents.slice";

const DRAFT_CARD_ID = -1;

describe("documents slice", () => {
  describe("addDraftCards", () => {
    it("adds draft cards and their original ids to the ones in the state", () => {
      const restoredCard = createMockCard({ id: -5, name: "Restored" });
      const initial: DocumentsState = {
        ...createStateWithDraftCard({ threshold: 42 }),
        draftCardOriginalIds: { [DRAFT_CARD_ID]: 10 },
      };

      const state = documentsReducer(
        initial,
        addDraftCards({
          draftCards: { [-5]: restoredCard },
          draftCardOriginalIds: { [-5]: 20 },
        }),
      );

      expect(state.draftCards).toEqual({
        ...initial.draftCards,
        [-5]: restoredCard,
      });
      expect(state.draftCardOriginalIds).toEqual({
        [DRAFT_CARD_ID]: 10,
        [-5]: 20,
      });
    });
  });

  describe("updateVizSettings", () => {
    it("merges the payload into the draft card's settings", () => {
      const state = documentsReducer(
        createStateWithDraftCard({ "card.title": "Title", threshold: 42 }),
        updateVizSettings({
          cardId: DRAFT_CARD_ID,
          settings: { threshold: 43 },
        }),
      );

      expect(getDraftCardSettings(state)).toEqual({
        "card.title": "Title",
        threshold: 43,
      });
    });

    it("ignores cards without a draft", () => {
      const initial = createStateWithDraftCard({ threshold: 42 });
      const state = documentsReducer(
        initial,
        updateVizSettings({ cardId: 1, settings: { threshold: 43 } }),
      );

      expect(state).toBe(initial);
    });
  });

  describe("replaceVizSettings", () => {
    it("drops keys missing from the payload", () => {
      const state = documentsReducer(
        createStateWithDraftCard({ "card.title": "Title", threshold: 42 }),
        replaceVizSettings({
          cardId: DRAFT_CARD_ID,
          settings: { "custom:plugin:threshold": 43 },
        }),
      );

      expect(getDraftCardSettings(state)).toEqual({
        "custom:plugin:threshold": 43,
      });
    });

    it("ignores cards without a draft", () => {
      const initial = createStateWithDraftCard({ threshold: 42 });
      const state = documentsReducer(
        initial,
        replaceVizSettings({ cardId: 1, settings: { threshold: 43 } }),
      );

      expect(state).toBe(initial);
    });
  });
});

function createStateWithDraftCard(
  visualization_settings: VisualizationSettings,
): DocumentsState {
  return {
    ...initialState,
    draftCards: {
      [DRAFT_CARD_ID]: createMockCard({
        id: DRAFT_CARD_ID,
        visualization_settings,
      }),
    },
  };
}

function getDraftCardSettings(state: DocumentsState) {
  return state.draftCards[DRAFT_CARD_ID].visualization_settings;
}
