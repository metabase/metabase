# filter-bar

This module forms the basis for the new rich-text filters experience.

## Model and data flow

Queries go through _multiple_ data transformations to be displayed in the rich-text editor:

```Lib.Query -> FilterTree -> Token -> Node```

A simplified explanation:

1. `Lib.Query`: filter-bar is _intentionally_ oblivious of it. Its user (QB) is responsible for mapping mb queries into filter-bar's types and back.
2. `FilterTree<F>`: externally-exposed representation of the query in a tree structure. `F` is an opaque filter type. User provides a `FilterBarAdapter<F>` to generate and render these filters.
3. `Token`: flattened representation, where nested AND/OR queries are turned into boolean operator tokens and, if needed, parentheses tokens.
4. tiptap's Nodes: rich text editor nodes. These have a structure close to Tokens, but currently-edited filter (draft) has more inner nodes

The transform chain is mostly symmetrical, except:

- edited (draft) nodes don't propagate changes back up until change is committed/aborted
- there are multiple valid ways to express nested queries as tokens (implicit ANDs, extra parentheses), and the editor will try to normalize those on blur
- illegal token sequences are possible for user to enter (e.g. unclosed parentheses), which cause the editor to stay in the error state until fixed. Some parse errors are deemed unambiguous and are fixed automatically on blur

## Terminology

- **FilterBar**: the whole thing. It consists of **Pills** and **Connectors**
- **Pill** represents a single filter. It can be a:
  - **Parts Pill** - an editable "column OP value" kind of filter
  - **Opaque Pill** - an uneditable filter (e.g. Segments)
  - **Expression Pill** - a text-based filter
- **Part** - a text label representing a column, an operator, or a value
- **Connector** - boolean operations (and, or) and parentheses
