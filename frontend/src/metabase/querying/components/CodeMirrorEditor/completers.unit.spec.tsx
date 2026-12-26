import {
  CompletionContext,
  type CompletionResult,
  type CompletionSource,
} from "@codemirror/autocomplete";
import { EditorState } from "@codemirror/state";
import fetchMock from "fetch-mock";

import {
  setupDatabaseAutocompleteSuggestionsEndpoint,
  setupDatabaseCardAutocompleteSuggestionsEndpoint,
  setupDatabaseCardColumnAutocompleteSuggestionsEndpoint,
  setupDatabaseCardColumnAutocompleteSuggestionsErrorEndpoint,
  setupNativeQuerySnippetEndpoints,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { act, renderWithProviders, waitFor } from "__support__/ui";
import type { State } from "metabase/redux/store";
import type {
  AutocompleteMatchStyle,
  AutocompleteSuggestion,
  CardAutocompleteSuggestion,
  CardColumnAutocompleteSuggestion,
  NativeQuerySnippet,
} from "metabase-types/api";
import {
  createMockCardAutocompleteSuggestion,
  createMockCardColumnAutocompleteSuggestion,
  createMockFieldAutocompleteSuggestion,
  createMockNativeQuerySnippet,
  createMockTableAutocompleteSuggestion,
} from "metabase-types/api/mocks";

import {
  useCardTagCompletion,
  useKeywordsCompletion,
  useLocalsCompletion,
  useReferencedCardCompletion,
  useSchemaCompletion,
  useSnippetCompletion,
} from "./completers";

function completer(
  useCompletion: () => CompletionSource,
  state?: Partial<State>,
) {
  let completer: CompletionSource | null = null;

  function Wrapper() {
    completer = useCompletion();
    return null;
  }

  renderWithProviders(<Wrapper />, {
    storeInitialState: state,
  });

  return async (doc: string) => {
    const activeCompleter = completer;
    if (!activeCompleter) {
      return null;
    }

    const cur = doc.indexOf("|");
    if (cur === -1) {
      throw new Error("Please use | to indicate the position of the cursor");
    }

    doc = doc.slice(0, cur) + doc.slice(cur + 1);

    const state = EditorState.create({
      doc,
      selection: { anchor: cur },
    });

    const ctx = new CompletionContext(state, cur, false);
    // Completers may trigger RTK Query requests, whose subscription state
    // updates re-render the Wrapper; run inside act so they stay wrapped.
    let result: Awaited<ReturnType<CompletionSource>> = null;
    await act(async () => {
      result = await activeCompleter(ctx);
    });
    return result;
  };
}

function isValidForText(result: CompletionResult | null, text: string) {
  const validFor = result?.validFor;
  if (typeof validFor !== "function") {
    throw new Error("The completion result has no validFor function");
  }
  return validFor(text, 0, text.length, EditorState.create({ doc: text }));
}

describe("useSchemaCompletion", () => {
  const DATABASE_ID = 1;
  const MOCK_RESULTS = [
    createMockFieldAutocompleteSuggestion({
      name: "SEATS",
      table_name: "ACCOUNTS",
      database_type: "INTEGER",
    }),
    createMockFieldAutocompleteSuggestion({
      name: "SOURCE",
      table_name: "PEOPLE",
      database_type: "VARCHAR",
    }),
  ];

  type SetupOpts = {
    databaseId?: number;
    matchStyle?: AutocompleteMatchStyle;
    results?: AutocompleteSuggestion[];
  };

  function setup({
    databaseId = DATABASE_ID,
    matchStyle = "prefix",
    results = MOCK_RESULTS,
  }: SetupOpts) {
    const state = createMockState({
      settings: mockSettings({
        "native-query-autocomplete-match-style": matchStyle,
      }),
    });

    const url = `path:/api/database/${databaseId}/autocomplete-suggestions`;
    setupDatabaseAutocompleteSuggestionsEndpoint({
      databaseId,
      suggestions: results,
    });

    const complete = completer(
      () => useSchemaCompletion({ databaseId: DATABASE_ID }),
      state,
    );

    return { complete, url };
  }

  it("should not call the endpoint if the cursor is inside an open tag", async () => {
    const { complete, url } = setup({ matchStyle: "prefix" });

    const results = await complete("SELECT {{ foo|");
    expect(results).toBe(null);
    expect(fetchMock.callHistory.calls(url)).toHaveLength(0);
  });

  it("should not call the endpoint if the cursor is inside a closed tag", async () => {
    const { complete, url } = setup({ matchStyle: "prefix" });
    const results = await complete("SELECT {{ foo| }}");
    expect(results).toBe(null);
    expect(fetchMock.callHistory.calls(url)).toHaveLength(0);
  });

  it("should not call the endpoint if the cursor is inside an open snippet tag", async () => {
    const { complete, url } = setup({ matchStyle: "prefix" });
    const results = await complete("SELECT {{ snippet: foo|");

    expect(results).toBe(null);
    expect(fetchMock.callHistory.calls(url)).toHaveLength(0);
  });

  it("should not call the endpoint if the cursor is inside a closed snippet tag", async () => {
    const { complete, url } = setup({ matchStyle: "prefix" });
    const results = await complete("SELECT {{ snippet: foo| }}");

    expect(results).toBe(null);
    expect(fetchMock.callHistory.calls(url)).toHaveLength(0);
  });

  it("should not call the endpoint if the cursor is inside an open card tag", async () => {
    const { complete, url } = setup({ matchStyle: "prefix" });
    const results = await complete("SELECT {{ #foo|");

    expect(results).toBe(null);
    expect(fetchMock.callHistory.calls(url)).toHaveLength(0);
  });

  it("should not call the endpoint if the cursor is inside a closed card tag", async () => {
    const { complete, url } = setup({ matchStyle: "prefix" });
    const results = await complete("SELECT {{ #foo| }}");

    expect(results).toBe(null);
    expect(fetchMock.callHistory.calls(url)).toHaveLength(0);
  });

  it("should complete even when inside a word", async () => {
    const { complete, url } = setup({ matchStyle: "prefix" });
    const results = await complete("AAA\nSELECT S|EA");

    expect(results).toEqual({
      from: 11,
      to: 14,
      validFor: expect.any(Function),
      options: [
        {
          label: "SEATS",
          detail: "ACCOUNTS INTEGER",
        },
        {
          label: "SOURCE",
          detail: "PEOPLE VARCHAR",
        },
      ],
    });
    expect(fetchMock.callHistory.calls(url)).toHaveLength(1);
  });

  it("should deduplicate results", async () => {
    const { complete, url } = setup({
      matchStyle: "prefix",
      results: [
        createMockFieldAutocompleteSuggestion({
          name: "SOURCE",
          table_name: "ACCOUNTS",
          database_type: "VARCHAR",
        }),
        createMockFieldAutocompleteSuggestion({
          name: "SOURCE",
          table_name: "ANALYTICS",
          database_type: "INTEGER",
        }),
      ],
    });
    const results = await complete("SELECT S|");

    expect(results).toEqual({
      from: 7,
      validFor: expect.any(Function),
      options: [
        {
          detail: "ACCOUNTS VARCHAR",
          label: "SOURCE",
        },
      ],
    });
    expect(fetchMock.callHistory.calls(url)).toHaveLength(1);
  });

  describe("native-query-autocomplete-match-style = off", () => {
    const matchStyle = "off";

    it("should not call the endpoint", async () => {
      const { complete, url } = setup({ matchStyle });
      const result = await complete("SELECT S|");

      expect(result).toEqual(null);
      expect(fetchMock.callHistory.calls(url)).toHaveLength(0);
    });
  });

  describe("native-query-autocomplete-match-style = prefix", () => {
    const matchStyle = "prefix";

    it("should call the endpoint with the current word", async () => {
      const { complete, url } = setup({ matchStyle });
      const result = await complete("SELECT S|");

      const calls = fetchMock.callHistory.calls(url);
      expect(calls).toHaveLength(1);
      expect(new URL(calls[0].url).searchParams.get("prefix")).toBe("S");

      expect(result).toEqual({
        from: 7,
        validFor: expect.any(Function),
        options: [
          {
            label: "SEATS",
            detail: "ACCOUNTS INTEGER",
          },
          {
            label: "SOURCE",
            detail: "PEOPLE VARCHAR",
          },
        ],
      });
    });
  });

  describe("native-query-autocomplete-match-style = substring", () => {
    const matchStyle = "substring";

    it("should call the endpoint with the current word", async () => {
      const { complete, url } = setup({ matchStyle });
      const result = await complete("SELECT S|");

      const calls = fetchMock.callHistory.calls(url);

      expect(calls).toHaveLength(1);
      expect(new URL(calls[0].url).searchParams.get("substring")).toBe("S");

      expect(result).toEqual({
        from: 7,
        validFor: expect.any(Function),
        options: [
          {
            label: "SEATS",
            detail: "ACCOUNTS INTEGER",
          },
          {
            label: "SOURCE",
            detail: "PEOPLE VARCHAR",
          },
        ],
      });
    });
  });

  it.each([
    { query: "SELECT SE| FROM accounts", to: undefined },
    { query: "SELECT SE|A FROM accounts", to: 10 },
  ])(
    "should replace only the word at the cursor: $query",
    async ({ query, to }) => {
      const { complete } = setup({});
      expect(await complete(query)).toMatchObject({ from: 7, to });
    },
  );

  it.each([
    { count: 49, isValid: true },
    { count: 50, isValid: false },
  ])(
    "should request tables and fields again for the next letter only when the list is full: $count suggestions",
    async ({ count, isValid }) => {
      const { complete } = setup({
        results: Array.from({ length: count }, (_, index) =>
          createMockFieldAutocompleteSuggestion({ name: `SEAT_${index}` }),
        ),
      });
      const result = await complete("SELECT SE|");

      expect(isValidForText(result, "SEA")).toBe(isValid);
    },
  );

  it("should describe tables", async () => {
    const { complete } = setup({
      results: [createMockTableAutocompleteSuggestion({ name: "ACCOUNTS" })],
    });
    expect(await complete("SELECT * FROM A|")).toMatchObject({
      options: [{ label: "ACCOUNTS", detail: "Table" }],
    });
  });
});

describe("useSnippetCompletion", () => {
  const MOCK_RESULTS = [
    createMockNativeQuerySnippet({ id: 1, name: "Foobar" }),
    createMockNativeQuerySnippet({ id: 2, name: "Barbaz" }),
  ];

  const url = "path:/api/native-query-snippet";

  type SetupOpts = {
    results?: NativeQuerySnippet[];
  };

  async function setup({ results = MOCK_RESULTS }: SetupOpts = {}) {
    setupNativeQuerySnippetEndpoints({ snippets: results });

    const complete = completer(() => useSnippetCompletion());

    // the call gets made once before completing so it's always made
    await waitFor(() => {
      expect(fetchMock.callHistory.calls(url)).toHaveLength(1);
    });
    return { complete };
  }

  it("should not return snippet completions when not in a tag", async () => {
    const { complete } = await setup();
    const results = await complete("SELECT S|");
    expect(results).toBe(null);
  });

  it("should not return snippet completions when in a parameter tag", async () => {
    const { complete } = await setup();
    const results = await complete("SELECT {{ foo| }}");
    expect(results).toBe(null);
  });

  it("should not return snippet completions when in a card tag", async () => {
    const { complete } = await setup();
    const results = await complete("SELECT {{ #foo| }}");
    expect(results).toBe(null);
  });

  it("should return snippet completions when in an open snippet tag", async () => {
    const { complete } = await setup();

    await waitFor(async () => {
      const results = await complete("{{ snippet: fo| ");
      expect(results).toEqual({
        from: 12,
        to: 14,
        options: [
          {
            label: "Foobar",
            apply: "Foobar }}",
            detail: "Snippet",
          },
        ],
      });
    });
  });

  it("should return snippet completions when in an open snippet tag, inside a word", async () => {
    const { complete } = await setup();

    await waitFor(async () => {
      const results = await complete("{{ snippet: fo|o ");
      expect(results).toEqual({
        from: 12,
        to: 15,
        options: [
          {
            label: "Foobar",
            apply: "Foobar }}",
            detail: "Snippet",
          },
        ],
      });
    });
  });

  it("should return snippet completions when in a closed snippet tag", async () => {
    const { complete } = await setup();

    await waitFor(async () => {
      const results = await complete("{{ snippet: fo| }}");
      expect(results).toEqual({
        from: 12,
        to: 14,
        options: [
          {
            label: "Foobar",
            apply: "Foobar",
            detail: "Snippet",
          },
        ],
      });
    });
  });

  it("should return snippet completions when in a closed snippet tag, inside a word", async () => {
    const { complete } = await setup();

    await waitFor(async () => {
      const results = await complete("{{ snippet: fo|o }}");
      expect(results).toEqual({
        from: 12,
        to: 15,
        options: [
          {
            label: "Foobar",
            apply: "Foobar",
            detail: "Snippet",
          },
        ],
      });
    });
  });
});

describe("useCardTagCompletion", () => {
  const DATABASE_ID = 1;
  const MOCK_RESULTS = [
    createMockCardAutocompleteSuggestion({
      id: 51,
      name: "Foo Bar",
      type: "question",
      collection_name: "Custom collection",
    }),
    createMockCardAutocompleteSuggestion({
      id: 42,
      name: "Bar Baz",
      type: "metric",
      collection_name: "Custom collection",
    }),
  ];

  type SetupOpts = {
    databaseId?: number;
    results?: CardAutocompleteSuggestion[];
  };

  function setup({
    databaseId = DATABASE_ID,
    results = MOCK_RESULTS,
  }: SetupOpts = {}) {
    const url = `path:/api/database/${databaseId}/card-autocomplete-suggestions`;
    setupDatabaseCardAutocompleteSuggestionsEndpoint({
      databaseId,
      suggestions: results,
    });

    const complete = completer(() => useCardTagCompletion({ databaseId }));

    return { complete, url };
  }

  it("should not call card completion endpoint when not in a card tag", async () => {
    const queries = [
      // none of these should trigger a call
      "SELECT Fo|",
      "SELECT {{ snippet: Fo|",
      "SELECT {{ snippet: Fo| }}",
      "SELECT {{ Fo|",
      "SELECT {{ Fo| }}",
    ];
    const { complete, url } = setup();

    for (const query of queries) {
      const result = await complete(query);
      expect(result).toBe(null);
    }

    expect(fetchMock.callHistory.calls(url)).toHaveLength(0);
  });

  it("should autocomplete cards when inside an open card tag", async () => {
    const { complete, url } = setup();
    const results = await complete("SELECT {{ #bar|");

    expect(results).toEqual({
      from: 10,
      to: 14,
      validFor: expect.any(Function),
      options: [
        {
          label: "#51-foo-bar",
          apply: "#51-foo-bar }}",
          detail: "Question in Custom collection",
        },
        {
          label: "#42-bar-baz",
          apply: "#42-bar-baz }}",
          detail: "Metric in Custom collection",
        },
      ],
    });
    expect(fetchMock.callHistory.calls(url)).toHaveLength(1);
  });

  it("should autocomplete cards when inside an open card tag, inside a word", async () => {
    const { complete, url } = setup();
    const results = await complete("SELECT {{ #ba|r");

    expect(results).toEqual({
      from: 10,
      to: 14,
      validFor: expect.any(Function),
      options: [
        {
          label: "#51-foo-bar",
          apply: "#51-foo-bar }}",
          detail: "Question in Custom collection",
        },
        {
          label: "#42-bar-baz",
          apply: "#42-bar-baz }}",
          detail: "Metric in Custom collection",
        },
      ],
    });
    expect(fetchMock.callHistory.calls(url)).toHaveLength(1);
  });

  it("should autocomplete cards when inside a closed card tag", async () => {
    const { complete, url } = setup();
    const results = await complete("SELECT {{ #bar| }}");

    expect(results).toEqual({
      from: 10,
      to: 14,
      validFor: expect.any(Function),
      options: [
        {
          label: "#51-foo-bar",
          apply: "#51-foo-bar",
          detail: "Question in Custom collection",
        },
        {
          label: "#42-bar-baz",
          apply: "#42-bar-baz",
          detail: "Metric in Custom collection",
        },
      ],
    });
    expect(fetchMock.callHistory.calls(url)).toHaveLength(1);
  });

  it("should describe models in the root collection", async () => {
    const { complete } = setup({
      results: [
        createMockCardAutocompleteSuggestion({
          id: 7,
          name: "People Model",
          type: "model",
          collection_name: null,
        }),
      ],
    });
    const results = await complete("SELECT {{ #people|");

    expect(results).toEqual({
      from: 10,
      to: 17,
      validFor: expect.any(Function),
      options: [
        {
          label: "#7-people-model",
          apply: "#7-people-model }}",
          detail: "Model in Our analytics",
        },
      ],
    });
  });

  it("should autocomplete cards when inside a closed card tag, inside a word", async () => {
    const { complete, url } = setup();
    const results = await complete("SELECT {{ #ba|r }}");

    expect(results).toEqual({
      from: 10,
      to: 14,
      validFor: expect.any(Function),
      options: [
        {
          label: "#51-foo-bar",
          apply: "#51-foo-bar",
          detail: "Question in Custom collection",
        },
        {
          label: "#42-bar-baz",
          apply: "#42-bar-baz",
          detail: "Metric in Custom collection",
        },
      ],
    });
    expect(fetchMock.callHistory.calls(url)).toHaveLength(1);
  });
});

describe("useReferencedCardCompletion", () => {
  const DATABASE_ID = 1;
  const MOCK_RESULTS = [
    createMockCardColumnAutocompleteSuggestion({
      name: "Foobar",
      card_name: "Referenced Question",
      database_type: "varchar",
    }),
    createMockCardColumnAutocompleteSuggestion({
      name: "Bar",
      card_name: "Referenced Question",
      database_type: "varchar",
    }),
  ];

  type SetupOpts = {
    databaseId?: number;
    cardIds?: number[];
    matchStyle?: AutocompleteMatchStyle;
    results?: CardColumnAutocompleteSuggestion[];
    hasError?: boolean;
  };

  function setup({
    databaseId = DATABASE_ID,
    cardIds = [42],
    matchStyle = "substring",
    results = MOCK_RESULTS,
    hasError = false,
  }: SetupOpts = {}) {
    const state = createMockState({
      settings: mockSettings({
        "native-query-autocomplete-match-style": matchStyle,
      }),
    });

    const url = `path:/api/database/${databaseId}/card-column-autocomplete-suggestions`;
    if (hasError) {
      setupDatabaseCardColumnAutocompleteSuggestionsErrorEndpoint({
        databaseId,
      });
    } else {
      setupDatabaseCardColumnAutocompleteSuggestionsEndpoint({
        databaseId,
        suggestions: results,
      });
    }

    const complete = completer(
      () =>
        useReferencedCardCompletion({ databaseId, referencedCardIds: cardIds }),
      state,
    );

    return { complete, url };
  }

  it("should not be triggered inside of tags or snippets", async () => {
    const queries = [
      // none of these should trigger a call
      "SELECT {{ #foo|",
      "SELECT {{ #foo| }}",
      "SELECT {{ snippet: Fo|",
      "SELECT {{ snippet: Fo| }}",
      "SELECT {{ Fo|",
      "SELECT {{ Fo| }}",
    ];
    const { complete, url } = setup();

    for (const query of queries) {
      const result = await complete(query);
      expect(result).toBe(null);
    }

    expect(fetchMock.callHistory.calls(url)).toHaveLength(0);
  });

  it("should not call the endpoint when the query does not reference cards", async () => {
    const { complete, url } = setup({ cardIds: [] });
    expect(await complete("SELECT Ba|")).toBe(null);
    expect(fetchMock.callHistory.calls(url)).toHaveLength(0);
  });

  it("should not call the endpoint when autocomplete is off", async () => {
    const { complete, url } = setup({ matchStyle: "off" });
    expect(await complete("SELECT Ba|")).toBe(null);
    expect(fetchMock.callHistory.calls(url)).toHaveLength(0);
  });

  it.each(["substring", "prefix"] as const)(
    "should request the columns of all referenced cards by %s",
    async (matchStyle) => {
      const { complete, url } = setup({ cardIds: [42, 51], matchStyle });
      await complete("SELECT Ba|");

      const calls = fetchMock.callHistory.calls(url);
      expect(calls).toHaveLength(1);
      const { searchParams } = new URL(calls[0].url);
      expect(searchParams.getAll("card-ids")).toEqual(["42", "51"]);
      expect(searchParams.get(matchStyle)).toBe("Ba");
    },
  );

  it("should return columns from referenced cards", async () => {
    const { complete } = setup();
    const results = await complete("SELECT Ba|");
    expect(results).toEqual({
      from: 7,
      validFor: expect.any(Function),
      options: [
        {
          label: "Foobar",
          detail: "Referenced Question varchar",
        },
        { label: "Bar", detail: "Referenced Question varchar" },
      ],
    });
  });

  it("should return columns from referenced cards, inside word", async () => {
    const { complete } = setup();
    const results = await complete("SELECT Ba|r");
    expect(results).toEqual({
      from: 7,
      to: 10,
      validFor: expect.any(Function),
      options: [
        {
          label: "Foobar",
          detail: "Referenced Question varchar",
        },
        { label: "Bar", detail: "Referenced Question varchar" },
      ],
    });
  });

  it.each([
    { count: 49, isValid: true },
    { count: 50, isValid: false },
  ])(
    "should request card columns again for the next letter only when the list is full: $count suggestions",
    async ({ count, isValid }) => {
      const { complete } = setup({
        results: Array.from({ length: count }, (_, index) =>
          createMockCardColumnAutocompleteSuggestion({ name: `Bar_${index}` }),
        ),
      });
      const result = await complete("SELECT Ba|");

      expect(isValidForText(result, "Bar")).toBe(isValid);
    },
  );

  it("should reuse the response for a repeated search", async () => {
    const { complete, url } = setup();
    await complete("SELECT Ba|");
    await complete("SELECT Ba|");

    expect(fetchMock.callHistory.calls(url)).toHaveLength(1);
  });

  it("should show only the card name for a column without a database type", async () => {
    const { complete } = setup({
      results: [
        createMockCardColumnAutocompleteSuggestion({
          name: "Bar",
          card_name: "Referenced Question",
          database_type: null,
        }),
      ],
    });

    expect(await complete("SELECT Ba|")).toMatchObject({
      options: [{ label: "Bar", detail: "Referenced Question" }],
    });
  });

  it("should return no suggestions when the referenced cards have no matching columns", async () => {
    const { complete, url } = setup({ results: [] });

    expect(await complete("SELECT Ba|")).toMatchObject({ options: [] });
    expect(fetchMock.callHistory.calls(url)).toHaveLength(1);
  });

  it("should return no suggestions when the card column request fails", async () => {
    const { complete, url } = setup({ hasError: true });

    expect(await complete("SELECT Ba|")).toBe(null);
    expect(fetchMock.callHistory.calls(url)).toHaveLength(1);
  });
});

describe("useLocalsCompletion", () => {
  function setup({ engine = "h2" }: { engine?: string | null } = {}) {
    const complete = completer(() => useLocalsCompletion({ engine }));
    return { complete };
  }

  it("should complete locals from a sql query", async () => {
    const { complete } = setup({ engine: "postgres" });
    const results = await complete("SELECT Foo as Bar FROM Baz SORT BY ba|");
    expect(results).toEqual({
      from: 35,
      to: undefined,
      options: [
        {
          label: "Bar",
          detail: "local",
        },
        {
          label: "Baz",
          detail: "local",
        },
      ],
    });
  });

  it("should complete locals from a sql query, inside a word", async () => {
    const { complete } = setup({ engine: "postgres" });
    const results = await complete("SELECT Foo as Bar FROM Baz SORT BY b|a");
    expect(results).toEqual({
      from: 35,
      to: 37,
      options: [
        {
          label: "Bar",
          detail: "local",
        },
        {
          label: "Baz",
          detail: "local",
        },
      ],
    });
  });

  it.each([
    { query: "SELECT Foo as Bar FROM Baz SORT BY ba| ASC", to: undefined },
    { query: "SELECT Foo as Bar FROM Baz SORT BY b|a ASC", to: 37 },
  ])(
    "should replace only the word at the cursor: $query",
    async ({ query, to }) => {
      const { complete } = setup({ engine: "postgres" });
      expect(await complete(query)).toEqual({
        from: 35,
        to,
        options: [
          { label: "Bar", detail: "local" },
          { label: "Baz", detail: "local" },
        ],
      });
    },
  );

  it("should not complete locals that come from the dialect", async () => {
    const { complete } = setup({ engine: "postgres" });
    const results = await complete(
      "SELECT count(Foo) as Bar FROM Baz SORT BY co|",
    );
    // do not complete "count"
    expect(results).toBe(null);
  });

  it("should not complete quoted locals that come from the dialect", async () => {
    const { complete } = setup({ engine: "postgres" });
    const results = await complete(
      `SELECT foo as "QUOTED_local" FROM bar WHERE QUO|`,
    );
    expect(results).toEqual({
      from: 44,
      options: [
        {
          label: "QUOTED_local",
          detail: "local",
        },
      ],
    });
  });

  it.each([
    {
      name: "aliases",
      query:
        "SELECT date_trunc('month', CREATED_AT) as order_month FROM ORDERS GROUP BY order_mo|",
      from: 75,
      label: "order_month",
    },
    {
      name: "quoted aliases",
      query: `SELECT foo as "QUOTED_local" FROM ORDERS GROUP BY QU|`,
      from: 50,
      label: "QUOTED_local",
    },
  ])("should complete $name in an h2 query", async ({ query, from, label }) => {
    const { complete } = setup({ engine: "h2" });
    const results = await complete(query);
    expect(results).toEqual({
      from,
      options: [{ label, detail: "local" }],
    });
  });

  it("should not complete locals in a non-sql query", async () => {
    const { complete } = setup({ engine: "mongo" });
    const results = await complete("{|}");
    expect(results).toBe(null);
  });
});

describe("useKeywordsCompletion", () => {
  type SetupOpts = {
    engine?: string;
  };

  function setup({ engine = "sql" }: SetupOpts = {}) {
    const complete = completer(() => useKeywordsCompletion({ engine }));
    return { complete };
  }

  describe("sql", () => {
    it("should complete sql keywords", async () => {
      const { complete } = setup({ engine: "sql" });
      const results = await complete("SEL|");
      expect(results).toEqual({
        from: 0,
        to: undefined,
        options: [
          {
            detail: "keyword",
            label: "SELECT",
          },
        ],
      });
    });

    it("should complete sql keywords, inside a word", async () => {
      const { complete } = setup({ engine: "sql" });
      const results = await complete("SEL|E");
      expect(results).toEqual({
        from: 0,
        to: 4,
        options: [
          {
            detail: "keyword",
            label: "SELECT",
          },
        ],
      });
    });

    it.each([
      { query: "SELE| * FROM table", to: undefined },
      { query: "SEL|E * FROM table", to: 4 },
    ])(
      "should replace only the word at the cursor: $query",
      async ({ query, to }) => {
        const { complete } = setup({ engine: "sql" });
        expect(await complete(query)).toEqual({
          from: 0,
          to,
          options: [{ label: "SELECT", detail: "keyword" }],
        });
      },
    );

    it("should not complete keywords inside of tags or snippets", async () => {
      const queries = [
        // none of these should trigger a call
        "SELECT {{ #foo|",
        "SELECT {{ #foo| }}",
        "SELECT {{ snippet: Fo|",
        "SELECT {{ snippet: Fo| }}",
        "SELECT {{ Fo|",
        "SELECT {{ Fo| }}",
      ];
      const { complete } = setup();

      for (const query of queries) {
        const result = await complete(query);
        expect(result).toBe(null);
      }
    });
  });

  describe("mongo", () => {
    it("should complete mongo keywords", async () => {
      const { complete } = setup({ engine: "mongo" });
      const results = await complete(`{ "$filt|`);
      expect(results).toEqual({
        from: 3,
        to: undefined,
        options: [
          {
            detail: "keyword",
            label: "$filter",
          },
        ],
      });
    });

    it("should complete mongo keywords, inside word", async () => {
      const { complete } = setup({ engine: "mongo" });
      const results = await complete(`{ "$fil|t`);
      expect(results).toEqual({
        from: 3,
        to: 8,
        options: [
          {
            detail: "keyword",
            label: "$fill",
          },
          {
            detail: "keyword",
            label: "$filter",
          },
        ],
      });
    });

    it("should not complete keywords inside of tags or snippets", async () => {
      const queries = [
        // none of these should trigger a call
        `{ "$filter": {{ #$fil|`,
        `{ "$filter": {{ #$fil| }}`,
        `{ "$filter": {{ snippet: $fil|`,
        `{ "$filter": {{ snippet: $fil| }}`,
        `{ "$filter": {{ $fil|`,
        `{ "$filter": {{ $fil| }}`,
      ];
      const { complete } = setup();

      for (const query of queries) {
        const result = await complete(query);
        expect(result).toBe(null);
      }
    });
  });
});
