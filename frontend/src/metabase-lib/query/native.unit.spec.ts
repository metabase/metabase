import * as Lib from "metabase-lib";

import { SAMPLE_DATABASE, SAMPLE_METADATA } from "./test-helpers";

describe("native query template tags", () => {
  let metadataProvider: Lib.MetadataProvider;

  beforeEach(() => {
    metadataProvider = Lib.metadataProvider(
      SAMPLE_DATABASE.id,
      SAMPLE_METADATA,
    );
  });

  it("should preserve required attribute when creating native query (metabase#38263)", () => {
    const queryText = "SELECT * FROM orders WHERE state = {{state}}";
    const query = Lib.nativeQuery(
      SAMPLE_DATABASE.id,
      metadataProvider,
      queryText,
    );

    const templateTags = [
      {
        id: "5b1cf042-45b0-4b4d-90e2-008973dc0358",
        name: "state",
        "display-name": "State",
        type: "text" as const,
        required: true,
        default: null,
      },
    ];

    const queryWithTags = Lib.withTemplateTags(query, templateTags);
    const updatedQuery = Lib.withNativeQuery(queryWithTags, queryText);
    const retrievedTags = Lib.templateTags(updatedQuery);

    expect(retrievedTags[0].required).toBe(true);
  });

  it("should preserve required=false attribute (metabase#38263)", () => {
    const queryText = "SELECT * FROM orders WHERE state = {{state}}";
    const query = Lib.nativeQuery(
      SAMPLE_DATABASE.id,
      metadataProvider,
      queryText,
    );

    // Set template tags with required=false
    const templateTags = [
      {
        id: "state-id",
        name: "state",
        "display-name": "State",
        type: "text" as const,
        required: false,
        default: "CA",
      },
    ];

    const queryWithTags = Lib.withTemplateTags(query, templateTags);
    const retrievedTags = Lib.templateTags(queryWithTags);

    expect(retrievedTags[0].required).toBe(false);
  });

  it("should preserve tags and report validation errors for unclosed template tags (metabase#80942)", () => {
    const expectedError =
      "Invalid query: found '[[' or '{{' with no matching ']]' or '}}'";
    const initialSql = "SELECT * FROM orders WHERE state = {{state}}";
    const templateTags = [
      {
        id: "state-id",
        name: "state",
        "display-name": "State",
        type: "text" as const,
        required: true,
        default: "CA",
      },
    ];

    const initialQuery = Lib.withTemplateTags(
      Lib.nativeQuery(SAMPLE_DATABASE.id, metadataProvider, initialSql),
      templateTags,
    );

    const unclosedTagQuery = Lib.withNativeQuery(
      initialQuery,
      "SELECT * FROM orders WHERE state = {{state",
    );
    expect(Lib.rawNativeQuery(unclosedTagQuery)).toBe(
      "SELECT * FROM orders WHERE state = {{state",
    );
    expect(Lib.templateTags(unclosedTagQuery)).toEqual(
      Lib.templateTags(initialQuery),
    );
    expect(Lib.validateTemplateTags(unclosedTagQuery)).toEqual([
      { message: expectedError },
    ]);
    expect(Lib.canSave(unclosedTagQuery, "question")).toBe(false);
    expect(Lib.canRun(unclosedTagQuery, "question")).toBe(false);

    const unclosedOptionalQuery = Lib.withNativeQuery(
      initialQuery,
      "SELECT * FROM orders [[WHERE state = {{state}}",
    );
    expect(Lib.validateTemplateTags(unclosedOptionalQuery)).toEqual([
      { message: expectedError },
    ]);
    expect(Lib.canSave(unclosedOptionalQuery, "question")).toBe(false);
    expect(Lib.canRun(unclosedOptionalQuery, "question")).toBe(false);

    const fixedQuery = Lib.withNativeQuery(unclosedTagQuery, initialSql);
    expect(Lib.validateTemplateTags(fixedQuery)).toEqual([]);
    expect(Lib.canSave(fixedQuery, "question")).toBe(true);
    expect(Lib.canRun(fixedQuery, "question")).toBe(true);
    expect(Lib.templateTags(fixedQuery)).toEqual(
      Lib.templateTags(initialQuery),
    );
  });
});
