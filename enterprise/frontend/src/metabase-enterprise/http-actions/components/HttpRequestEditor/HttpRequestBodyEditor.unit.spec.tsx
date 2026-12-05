jest.unmock("@uiw/react-codemirror");

import {
  CompletionContext,
  type CompletionSource,
} from "@codemirror/autocomplete";
import { EditorView } from "@codemirror/view";
import { useFormikContext } from "formik";

import { act, renderWithProviders, screen } from "__support__/ui";
import { FormProvider } from "metabase/forms";
import { checkNotNull } from "metabase/utils/types";
import type { HttpActionDefinition } from "metabase-types/api";

import {
  type HttpRequestFormValues,
  toFormValues,
} from "../../hooks/use-http-request-form";
import { HttpActionFormFields } from "../HttpActionForm";

import { HttpRequestBodyEditor } from "./HttpRequestBodyEditor";

function setup(definition: HttpActionDefinition | undefined) {
  renderWithProviders(
    <FormProvider
      initialValues={toFormValues("", definition)}
      onSubmit={jest.fn()}
    >
      <HttpActionFormFields errors={{}} readOnly={false}>
        <BoundBodyEditor />
      </HttpActionFormFields>
    </FormProvider>,
  );
}

function BoundBodyEditor() {
  const { values } = useFormikContext<HttpRequestFormValues>();
  return (
    <HttpRequestBodyEditor
      request={values.http_action.request}
      placeholderOptions={["params.deal_id", "user.email"]}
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

const GRAPHQL: HttpActionDefinition = {
  request: {
    method: "POST",
    url: "https://api.linear.app/graphql",
    body: { type: "graphql", query: "{ viewer { id } }" },
  },
};

describe("HttpRequestBodyEditor", () => {
  it.each([
    {
      editor: "GraphQL query",
      definition: GRAPHQL,
      text: '{ a(b: "{{par',
      labels: [],
    },
    {
      editor: "GraphQL variables",
      definition: GRAPHQL,
      text: '{"b": "{{par',
      labels: ["{{params.deal_id}}"],
    },
    {
      editor: "JSON body",
      definition: undefined,
      text: '{"b": "{{us',
      labels: ["{{user.email}}"],
    },
  ])(
    "completes in the $editor: $labels",
    async ({ editor, definition, text, labels }) => {
      setup(definition);

      expect(await getCompletionLabels(editor, text)).toEqual(labels);
    },
  );
});
