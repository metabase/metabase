import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";
import { addLocale, useLocale } from "ttag";

import {
  findRequests,
  setupCardEndpoints,
  setupCollectionItemsEndpoint,
  setupSchemaTablesNotFoundEndpoint,
  setupSearchErrorEndpoint,
  setupTableEndpoints,
} from "__support__/server-mocks";
import { screen, waitFor, within } from "__support__/ui";
import type { SearchRequest } from "metabase-types/api";
import {
  createMockCard,
  createMockCollection,
  createMockCollectionItem,
  createMockDatabase,
  createMockTable,
} from "metabase-types/api/mocks";

import { setup } from "./setup";

describe("MiniPicker", () => {
  it("renders the MiniPicker", async () => {
    await setup();
    expect(await screen.findByTestId("mini-picker")).toBeInTheDocument();
  });

  it("shows browse when the onBrowseAll prop is provided", async () => {
    await setup({ onBrowseAll: jest.fn() });
    expect(await screen.findByText("Browse all")).toBeInTheDocument();
  });

  it("does not show browse when the onBrowseAll prop is not provided", async () => {
    await setup({ onBrowseAll: undefined });
    expect(screen.queryByText("Browse all")).not.toBeInTheDocument();
  });

  it("records recent items when an item is picked", async () => {
    const { onChangeSpy } = await setup();
    await userEvent.click(await screen.findByText("Mini Db"));
    await userEvent.click(await screen.findByText("public"));
    await userEvent.click(await screen.findByText("roads"));

    expect(onChangeSpy).toHaveBeenCalledWith({
      id: 2,
      model: "table",
      name: "roads",
      db_id: 1,
    });

    const [req] = await findRequests("POST");

    expect(req.url).toContain("/api/activity/recents");
    expect(req.body).toEqual({
      context: "selection",
      model: "table",
      model_id: 2,
    });
  });

  it("shows 'Collections' when an adult decides you can't have access to Our analytics", async () => {
    await setup({}, { hasAccessToRoot: false });

    expect(await screen.findByText("Collections")).toBeInTheDocument();
    expect(screen.queryByText("Our analytics")).not.toBeInTheDocument();

    // Should still be able to navigate into collections
    await userEvent.click(await screen.findByText("Collections"));
    expect(await screen.findByText("more things")).toBeInTheDocument();
  });

  it("lists every database when there are many of them (metabase#15591)", async () => {
    const extraDatabases = Array.from({ length: 10 }, (_, index) =>
      createMockDatabase({ id: 100 + index, name: `Sample${index}` }),
    );
    await setup({}, { extraDatabases });

    const miniPicker = await screen.findByTestId("mini-picker");
    expect(await within(miniPicker).findByText("Sample3")).toBeInTheDocument();
    expect(within(miniPicker).getByText("Sample9")).toBeInTheDocument();
    expect(within(miniPicker).getByText("Mini Db")).toBeInTheDocument();
  });

  describe("tables", () => {
    it("can pick a table from a db with multiple schemas", async () => {
      const { onChangeSpy } = await setup();
      await userEvent.click(await screen.findByText("Mini Db"));
      await userEvent.click(await screen.findByText("public"));
      await userEvent.click(await screen.findByText("weather"));

      expect(onChangeSpy).toHaveBeenCalledWith({
        id: 1,
        model: "table",
        name: "weather",
        db_id: 1,
      });
    });

    it("can pick a table from a db with a single schema", async () => {
      const { onChangeSpy } = await setup();
      await userEvent.click(await screen.findByText("Solo Db"));
      // doesn't show schema
      expect(screen.queryByText("only")).not.toBeInTheDocument();
      await userEvent.click(await screen.findByText("pride"));

      expect(onChangeSpy).toHaveBeenCalledWith({
        id: 6,
        model: "table",
        name: "pride",
        db_id: 2,
      });
    });

    it("can pick a table from a db with no schemas", async () => {
      const { onChangeSpy } = await setup();
      await userEvent.click(await screen.findByText("NoSchema Db"));
      // doesn't show schema
      expect(screen.queryByText("only")).not.toBeInTheDocument();
      await userEvent.click(await screen.findByText("mary"));

      expect(onChangeSpy).toHaveBeenCalledWith({
        id: 10,
        model: "table",
        name: "mary",
        db_id: 3,
      });
    });

    it("shows proper back headers when navigating into db and schema", async () => {
      await setup();
      await userEvent.click(await screen.findByText("Mini Db"));
      expect(await screen.findByText("Mini Db")).toBeInTheDocument(); // db header
      await userEvent.click(await screen.findByText("pokemon"));
      expect(await screen.findByText("pokemon")).toBeInTheDocument(); // schema header
      expect(await screen.findByText("pokedex")).toBeInTheDocument(); // table
    });

    it("should show a schema when provided a table as a value", async () => {
      await setup({
        value: {
          model: "table",
          id: 4,
          // @ts-expect-error - needed to make compatible with minipicker and entity picker
          db_id: 1,
          schema: "pokemon",
          name: "cards",
        },
      });
      expect(await screen.findByText("pokemon")).toBeInTheDocument();
      expect(await screen.findByText("cards")).toBeInTheDocument();
      expect(await screen.findByText("pokedex")).toBeInTheDocument();
    });

    it.each([
      {
        title: "synced schemas",
        databaseId: 1,
        expectedItems: ["public", "pokemon", "digimon"],
      },
      {
        title: "tables of only synced schema",
        databaseId: 2,
        expectedItems: ["pride", "prejudice"],
      },
    ])(
      "opens database at $title when value is table in schema that is no longer synced (metabase#67491)",
      async ({ databaseId, expectedItems }) => {
        const unsyncedTable = createMockTable({
          id: 99,
          db_id: databaseId,
          schema: "gone",
          display_name: "old table",
          active: false,
        });
        setupTableEndpoints(unsyncedTable);
        setupSchemaTablesNotFoundEndpoint(databaseId, "gone");

        await setup({
          value: {
            model: "table",
            id: unsyncedTable.id,
            database_id: databaseId,
          },
        });

        for (const name of expectedItems) {
          expect(await screen.findByText(name)).toBeInTheDocument();
        }
        expect(
          fetchMock.callHistory.called(`database-${databaseId}-schema-gone`),
        ).toBe(false);
      },
    );
  });

  describe("schemas", () => {
    it("can pick a named schema from a db with multiple schemas", async () => {
      const { onChangeSpy } = await setup({ models: ["schema"] });
      await userEvent.click(await screen.findByText("Mini Db"));
      await userEvent.click(await screen.findByText("public"));

      expect(onChangeSpy).toHaveBeenCalledWith({
        model: "schema",
        id: "public",
        database_id: 1,
        name: "public",
      });
      // terminates on the schema; never drills into tables
      expect(screen.queryByText("weather")).not.toBeInTheDocument();
    });

    it('auto-selects schema-less db (schema = "")', async () => {
      const { onChangeSpy } = await setup({ models: ["schema"] });
      await userEvent.click(await screen.findByText("NoSchema Db"));

      // selects immediately without showing a blank schema row
      await waitFor(() => {
        expect(onChangeSpy).toHaveBeenCalledWith({
          model: "schema",
          id: "",
          database_id: 3,
          name: "",
        });
      });

      // path resets back to the database list so the picker stays reopenable
      // instead of being stuck re-triggering the auto-select
      expect(await screen.findByText("Mini Db")).toBeInTheDocument();
      expect(await screen.findByText("Solo Db")).toBeInTheDocument();
    });

    it("does not auto-select a single named schema", async () => {
      const { onChangeSpy } = await setup({ models: ["schema"] });
      await userEvent.click(await screen.findByText("Solo Db"));

      // a named single schema is still a deliberate pick
      const onlySchema = await screen.findByText("only");
      expect(onChangeSpy).not.toHaveBeenCalled();

      await userEvent.click(onlySchema);
      expect(onChangeSpy).toHaveBeenCalledWith({
        model: "schema",
        id: "only",
        database_id: 2,
        name: "only",
      });
    });
  });

  describe("collections", () => {
    it("can pick a model", async () => {
      const { onChangeSpy } = await setup();
      await userEvent.click(await screen.findByText("Our analytics"));
      await userEvent.click(await screen.findByText("more things"));
      await userEvent.click(await screen.findByText("Meryton"));
      expect(onChangeSpy).toHaveBeenCalledWith({
        id: 203,
        model: "dataset",
        name: "Meryton",
      });
    });

    it("can pick a question", async () => {
      const { onChangeSpy } = await setup();
      await userEvent.click(await screen.findByText("Our analytics"));
      await userEvent.click(await screen.findByText("Brighton"));
      expect(onChangeSpy).toHaveBeenCalledWith({
        id: 102,
        model: "card",
        name: "Brighton",
      });
    });

    it("can pick a metric", async () => {
      const { onChangeSpy } = await setup();
      await userEvent.click(await screen.findByText("Our analytics"));
      expect(await screen.findByText("Brighton")).toBeInTheDocument();
      await userEvent.click(await screen.findByText("Catherine"));
      expect(onChangeSpy).toHaveBeenCalledWith({
        id: 106,
        model: "metric",
        name: "Catherine",
      });
    });

    it("ignores documents", async () => {
      await setup();
      await userEvent.click(await screen.findByText("Our analytics"));
      expect(await screen.findByText("Brighton")).toBeInTheDocument();
      expect(screen.queryByText("Longbourn")).not.toBeInTheDocument();
    });

    it("ignores metrics when the model is missing", async () => {
      await setup({
        models: ["table", "dataset", "card"],
      });
      await userEvent.click(await screen.findByText("Our analytics"));
      expect(await screen.findByText("Brighton")).toBeInTheDocument();
      expect(screen.queryByText("Catherine")).not.toBeInTheDocument();
    });

    it("shows the questions of a collection with a colon in its name (metabase#14287)", async () => {
      const COLON_COLLECTION_ID = 150;
      setupCollectionItemsEndpoint({
        collection: createMockCollection({ id: COLON_COLLECTION_ID }),
        collectionItems: [
          createMockCollectionItem({
            id: 151,
            model: "card",
            name: "Orders",
            collection_id: COLON_COLLECTION_ID,
          }),
        ],
      });
      const { onChangeSpy } = await setup(
        {},
        {
          extraRootItems: [
            createMockCollectionItem({
              id: COLON_COLLECTION_ID,
              model: "collection",
              name: "foo:bar",
              collection_id: "root",
              here: ["card"],
            }),
          ],
        },
      );

      await userEvent.click(await screen.findByText("Our analytics"));
      await userEvent.click(await screen.findByText("foo:bar"));
      await userEvent.click(await screen.findByText("Orders"));

      expect(onChangeSpy).toHaveBeenCalledWith({
        id: 151,
        model: "card",
        name: "Orders",
      });
      const itemRequests = (await findRequests("GET")).filter(({ url }) =>
        new URL(url).pathname.endsWith("/items"),
      );
      expect(itemRequests.map(({ url }) => new URL(url).pathname)).toEqual([
        "/api/collection/root/items",
        `/api/collection/${COLON_COLLECTION_ID}/items`,
      ]);
    });

    describe("with a non-English locale (metabase#25537)", () => {
      beforeAll(() => {
        addLocale("zz-fake", {
          headers: { "plural-forms": "nplurals=2; plural=(n != 1);" },
          translations: {
            "": {
              "Our analytics": {
                msgid: "Our analytics",
                msgstr: ["[zz] Our analytics"],
              },
            },
          },
        });
        useLocale("zz-fake");
      });

      afterAll(() => {
        // restore the default locale so later tests aren't affected
        useLocale("en");
      });

      it("can pick a saved model from the translated root collection", async () => {
        const { onChangeSpy } = await setup();
        expect(
          await screen.findByText("[zz] Our analytics"),
        ).toBeInTheDocument();
        expect(screen.queryByText("Our analytics")).not.toBeInTheDocument();

        await userEvent.click(screen.getByText("[zz] Our analytics"));
        await userEvent.click(await screen.findByText("Pemberly"));

        const itemRequests = (await findRequests("GET")).filter(({ url }) =>
          new URL(url).pathname.endsWith("/items"),
        );
        expect(itemRequests.map(({ url }) => new URL(url).pathname)).toEqual([
          "/api/collection/root/items",
        ]);
        expect(onChangeSpy).toHaveBeenCalledWith({
          id: 103,
          model: "dataset",
          name: "Pemberly",
        });
      });
    });

    it("should show a collection when provided a card as a value", async () => {
      setupCardEndpoints(
        createMockCard({
          id: 202,
          name: "Rosings",
          collection_id: 101,
          collection: createMockCollection({
            id: 101,
            effective_location: "/",
          }),
        }),
      );
      await setup({
        value: {
          id: 202,
          model: "card",
          database_id: 1,
        },
      });
      expect(await screen.findByText("more things")).toBeInTheDocument();
      expect(await screen.findByText("Rosings")).toBeInTheDocument();
      expect(await screen.findByText("Meryton")).toBeInTheDocument(); // sibling
      expect(screen.queryByText(/Our analytics/)).not.toBeInTheDocument(); // document sibling
    });
  });

  describe("search", () => {
    it("shows search results", async () => {
      await setup({ searchQuery: "e" });
      expect(await screen.findByText("Forster")).toBeInTheDocument();
      expect(await screen.findByText("Bingley")).toBeInTheDocument();
    });

    it("shows the collection name for collection items in search results", async () => {
      await setup({ searchQuery: "bing" });
      expect(await screen.findByText("Bingley")).toBeInTheDocument();
      expect(await screen.findByText("Misc Metrics")).toBeInTheDocument();
    });

    it("shows the collection name for our analytics", async () => {
      await setup({ searchQuery: "Fan" });
      expect(await screen.findByText("Fanny")).toBeInTheDocument();
      expect(await screen.findByText("Our analytics")).toBeInTheDocument();
    });

    it("shows db and schema names for table items in search results", async () => {
      await setup({ searchQuery: "wick" });
      expect(await screen.findByText("wickham")).toBeInTheDocument();
      expect(await screen.findByText("london (lydia)")).toBeInTheDocument();
    });

    it("shows collection name for a table in a collection", async () => {
      await setup({ searchQuery: "kit" });
      expect(await screen.findByText("Kitty")).toBeInTheDocument();
      expect(await screen.findByText("Misc Tables")).toBeInTheDocument();

      // should not show table or schema
      expect(screen.queryByText(/big_secret/)).not.toBeInTheDocument();
      expect(screen.queryByText(/also_secret/)).not.toBeInTheDocument();
    });

    it("properly filters search results", async () => {
      await setup({ searchQuery: "a" });
      expect(await screen.findByText("Lucas")).toBeInTheDocument();
      expect(screen.queryByText("Wickham")).not.toBeInTheDocument();
    });

    it("can pick a search result", async () => {
      const { onChangeSpy } = await setup({ searchQuery: "e" });
      expect(await screen.findByText("Forster")).toBeInTheDocument();
      expect(await screen.findByText("Bingley")).toBeInTheDocument();
      await userEvent.click(await screen.findByText("Bingley"));

      expect(onChangeSpy).toHaveBeenCalledWith(
        expect.objectContaining({
          id: 303,
          model: "metric",
          name: "Bingley",
        }),
      );
    });

    it("does not show databases in search results unless they are pickable", async () => {
      await setup({ searchQuery: "pem" });
      expect(await screen.findByText("No search results")).toBeInTheDocument();
      expect(screen.queryByText("Pemberley")).not.toBeInTheDocument();
    });

    it("can pick a database search result when databases are pickable", async () => {
      const { onChangeSpy } = await setup({
        searchQuery: "pem",
        models: ["table", "database"],
      });
      await userEvent.click(await screen.findByText("Pemberley"));

      expect(screen.queryByText("Our analytics")).not.toBeInTheDocument();
      expect(onChangeSpy).toHaveBeenCalledWith(
        expect.objectContaining({
          id: 501,
          model: "database",
          name: "Pemberley",
        }),
      );
    });

    it("shows why a search failed, instead of the results of an earlier one", async () => {
      await setup({ forceSearch: true, showSearchInput: true });
      expect(await screen.findByText("Lucas")).toBeInTheDocument();

      setupSearchErrorEndpoint({
        status: 503,
        message: "Search is unavailable in this worktree.",
      });
      await userEvent.type(screen.getByPlaceholderText("Search…"), "luc");

      expect(
        await screen.findByText("Search is unavailable in this worktree."),
      ).toBeInTheDocument();
      expect(screen.queryByText("No search results")).not.toBeInTheDocument();
      expect(screen.queryByText("Lucas")).not.toBeInTheDocument();
    });

    it("passes the local search input query to searchParams callbacks", async () => {
      const searchParams = jest.fn((params: SearchRequest) => {
        return params.q ? {} : { collection: 123 };
      });

      await setup({
        forceSearch: true,
        showSearchInput: true,
        searchParams,
      });

      await userEvent.type(screen.getByRole("textbox"), "bing");

      expect(searchParams).toHaveBeenCalledWith(
        expect.objectContaining({ q: "" }),
      );
      await waitFor(() => {
        expect(searchParams).toHaveBeenCalledWith(
          expect.objectContaining({ q: "bing" }),
        );
      });
    });
  });
});
