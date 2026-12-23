import type { DocumentContent } from "metabase-types/api";
import { createMockCard } from "metabase-types/api/mocks";

import { getBackupBody, withNewDraftCardIds } from "./backup-content";

const cardEmbed = (id: number) => ({
  type: "resizeNode",
  attrs: { height: 400 },
  content: [{ type: "cardEmbed", attrs: { id, name: null } }],
});

const paragraph = (text: string) => ({
  type: "paragraph",
  content: [{ type: "text", text }],
});

const createContent = (
  content: DocumentContent["content"],
): DocumentContent => ({ type: "doc", content });

describe("getBackupBody", () => {
  it("keeps only the draft cards that the document refers to", () => {
    const usedDraft = createMockCard({ id: -1 });
    const unusedDraft = createMockCard({ id: -2 });
    const document = createContent([cardEmbed(-1), cardEmbed(5)]);

    expect(
      getBackupBody({
        document,
        draftCards: { [-1]: usedDraft, [-2]: unusedDraft },
        draftCardOriginalIds: { [-1]: 10, [-2]: 20 },
      }),
    ).toEqual({
      document,
      draftCards: { [-1]: usedDraft },
      draftCardOriginalIds: { [-1]: 10 },
    });
  });
});

describe("withNewDraftCardIds", () => {
  it("gives the draft cards new ids and updates the charts that use them", () => {
    const body = {
      document: createContent([
        paragraph("Text"),
        cardEmbed(-1),
        cardEmbed(7),
        cardEmbed(-2),
        cardEmbed(-1),
      ]),
      draftCards: {
        [-1]: createMockCard({ id: -1, name: "First" }),
        [-2]: createMockCard({ id: -2, name: "Second" }),
      },
      draftCardOriginalIds: { [-2]: 42 },
    };
    const newIds = [-11, -12];
    const firstNewId = -11 - Object.keys(body.draftCards).indexOf("-1");
    const secondNewId = -11 - Object.keys(body.draftCards).indexOf("-2");

    const result = withNewDraftCardIds(body, () => newIds.shift() ?? 0);

    expect(result.draftCards).toEqual({
      [firstNewId]: createMockCard({ id: firstNewId, name: "First" }),
      [secondNewId]: createMockCard({ id: secondNewId, name: "Second" }),
    });
    expect(result.draftCardOriginalIds).toEqual({ [secondNewId]: 42 });
    expect(result.document).toEqual(
      createContent([
        paragraph("Text"),
        cardEmbed(firstNewId),
        cardEmbed(7),
        cardEmbed(secondNewId),
        cardEmbed(firstNewId),
      ]),
    );
  });

  it("does not change the body that it gets", () => {
    const document = createContent([cardEmbed(-1)]);
    const body = {
      document,
      draftCards: { [-1]: createMockCard({ id: -1 }) },
      draftCardOriginalIds: {},
    };

    withNewDraftCardIds(body, () => -5);

    expect(body.document).toEqual(createContent([cardEmbed(-1)]));
    expect(body.draftCards[-1].id).toBe(-1);
  });
});
