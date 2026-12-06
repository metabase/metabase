import { screen } from "__support__/ui";

import { renderFormFields } from "../../components/HttpActionForm/tests/setup";

import { useHttpRequestForm } from "./use-http-request-form";
import { toFormValues } from "./values";

function FormBlockers() {
  const { saveBlocker, testBlocker } = useHttpRequestForm(undefined);
  return (
    <output aria-label="Blockers">
      {JSON.stringify({ saveBlocker, testBlocker })}
    </output>
  );
}

describe("useHttpRequestForm", () => {
  it.each([
    { missing: "nothing", name: "lookupDeal", url: "https://crm.acme.com" },
    {
      missing: "a name, which only a save needs",
      name: " ",
      url: "https://crm.acme.com",
      blockers: { saveBlocker: "The action needs a name." },
    },
    {
      missing: "a URL",
      name: "lookupDeal",
      url: " ",
      blockers: {
        saveBlocker: "The request needs a URL.",
        testBlocker: "The request needs a URL.",
      },
    },
  ])("says what's missing: $missing", ({ name, url, blockers = {} }) => {
    renderFormFields(<FormBlockers />, {
      initialValues: toFormValues(name, { request: { method: "GET", url } }),
    });

    const shown: unknown = JSON.parse(
      screen.getByRole("status", { name: "Blockers" }).textContent ?? "null",
    );
    expect(shown).toEqual(blockers);
  });
});
