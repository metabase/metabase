import { getNextId } from "__support__/utils";

import { guardDocumentMember } from "./distortions-document-guard";

const PLUGIN_ID = getNextId();

describe("custom visualization sandbox: deny-by-default on document methods", () => {
  it("blocks a non-allowlisted method (document.write) with a throwing stand-in", () => {
    const blocked = guardDocumentMember(
      Document.prototype.write,
      PLUGIN_ID,
    ) as () => unknown;
    expect(blocked).toBeDefined();
    expect(() => blocked()).toThrow("blocked document.write");
  });

  it("lets an allowlisted node factory (document.createElement) pass through", () => {
    expect(
      guardDocumentMember(Document.prototype.createElement, PLUGIN_ID),
    ).toBeUndefined();
  });

  it("lets document.querySelector pass through (its result is still node-filtered)", () => {
    expect(
      guardDocumentMember(Document.prototype.querySelector, PLUGIN_ID),
    ).toBeUndefined();
  });

  it("does not block the Document constructor, so instanceof Document keeps working", () => {
    expect(
      guardDocumentMember(Document.prototype.constructor, PLUGIN_ID),
    ).toBeUndefined();
  });
});
