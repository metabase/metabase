jest.unmock("@uiw/react-codemirror");

import {
  CompletionContext,
  type CompletionSource,
} from "@codemirror/autocomplete";
import { EditorView } from "@codemirror/view";
import { useState } from "react";

import { act, renderWithProviders, screen } from "__support__/ui";
import { checkNotNull } from "metabase/utils/types";

import {
  type HttpRequestDraft,
  getHttpActionEditorDraft,
} from "../../hooks/use-http-action-draft";

import { HttpRequestBodyEditor } from "./HttpRequestBodyEditor";

type SetupOpts = {
  request: HttpRequestDraft;
};

function setup({ request }: SetupOpts) {
  renderWithProviders(
    <HttpRequestBodyEditorHarness initialRequest={request} />,
  );
}

type HttpRequestBodyEditorHarnessProps = {
  initialRequest: HttpRequestDraft;
};

// the editor puts back its value when it re-renders, so the request has to follow its edits
function HttpRequestBodyEditorHarness({
  initialRequest,
}: HttpRequestBodyEditorHarnessProps) {
  const [request, setRequest] = useState(initialRequest);
  return (
    <HttpRequestBodyEditor
      request={request}
      placeholderOptions={["params.deal_id", "user.email"]}
      errors={{}}
      readOnly={false}
      onChange={setRequest}
    />
  );
}

/**
 * What the editor labelled `label` offers to complete once `text` is typed in it, from each completion source it has
 * at the end of the text. The sources are asked directly, as the autocompletion plugin's debounce never settles in
 * jsdom.
 */
async function getCompletionLabels(
  label: string,
  text: string,
): Promise<string[]> {
  const view = checkNotNull(
    EditorView.findFromDOM(await screen.findByRole("textbox", { name: label })),
  );
  await act(async () => {
    view.dispatch({
      changes: { from: 0, to: view.state.doc.length, insert: text },
      selection: { anchor: text.length },
    });
  });
  const context = new CompletionContext(view.state, text.length, true);
  const results = await Promise.all(
    view.state
      .languageDataAt<CompletionSource>("autocomplete", text.length)
      .map((source) => source(context)),
  );
  return results.flatMap(
    (result) => result?.options.map((option) => option.label) ?? [],
  );
}

describe("HttpRequestBodyEditor", () => {
  it("completes placeholders in the variables, not in the query", async () => {
    const { request } = getHttpActionEditorDraft("", {
      request: {
        method: "POST",
        url: "https://api.linear.app/graphql",
        body: { type: "graphql", query: "{ viewer { id } }" },
      },
    });
    setup({ request });

    expect(await getCompletionLabels("GraphQL query", '{ a(b: "{{par')).toEqual(
      [],
    );
    expect(
      await getCompletionLabels("GraphQL variables", '{"b": "{{par'),
    ).toEqual(["{{params.deal_id}}"]);
  });

  it("completes placeholders in a JSON body", async () => {
    const { request } = getHttpActionEditorDraft("");
    setup({ request });

    expect(await getCompletionLabels("JSON body", '{"b": "{{us')).toEqual([
      "{{user.email}}",
    ]);
  });
});
