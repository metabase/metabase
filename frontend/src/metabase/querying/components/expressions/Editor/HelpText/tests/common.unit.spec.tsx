import { fireEvent, screen, within } from "@testing-library/react";

import { getBrokenUpTextMatcher, waitFor } from "__support__/ui";

import { setup } from "./setup";

describe("HelpText (OSS)", () => {
  it("should render expression function info, example and documentation link", async () => {
    await setup({
      enclosingFunction: {
        name: "concat",
      },
    });

    expect(
      await screen.findByText('concat([Last Name], ", ", [First Name])'),
    ).toBeInTheDocument();

    expect(
      screen.getByText(getBrokenUpTextMatcher("concat(value1, value2, …)")),
    ).toBeInTheDocument();

    expect(
      screen.getByText("Combine two or more strings of text together."),
    ).toBeInTheDocument();

    const link = screen.getByRole("link");
    expect(link).toBeInTheDocument();
    expect(link).toHaveProperty(
      "href",
      "https://www.metabase.com/docs/latest/questions/query-builder/expressions/concat?utm_source=product&utm_medium=docs&utm_campaign=expressions&utm_content=expression_help&source_plan=oss",
    );
  });

  it("should keep documentation link clicks from reaching the editor (metabase#54638)", async () => {
    await setup({
      enclosingFunction: {
        name: "case",
      },
    });

    const onDocumentMouseDown = jest.fn();
    document.addEventListener("mousedown", onDocumentMouseDown);

    const link = screen.getByRole("link", { name: /Learn more/ });
    expect(link).toHaveAttribute("target", "_blank");
    expect(link).toHaveAttribute(
      "href",
      "https://www.metabase.com/docs/latest/questions/query-builder/expressions/case?utm_source=product&utm_medium=docs&utm_campaign=expressions&utm_content=expression_help&source_plan=oss",
    );

    fireEvent.mouseDown(link);
    expect(onDocumentMouseDown).not.toHaveBeenCalled();

    expect(link).toBeInTheDocument();
    // `false` when a handler calls `preventDefault()`, which cancels navigation
    expect(fireEvent.click(link)).toBe(true);

    document.removeEventListener("mousedown", onDocumentMouseDown);
  });

  it("should handle expression function without arguments", async () => {
    await setup({
      enclosingFunction: {
        name: "cum-count",
      },
      expressionMode: "aggregation",
    });

    const exampleCodeEl = screen.getByTestId(
      "expression-helper-popover-structure",
    );
    expect(
      await within(exampleCodeEl).findByText("CumulativeCount()"),
    ).toBeInTheDocument();

    expect(
      screen.getByText("The additive total of rows across a breakout."),
    ).toBeInTheDocument();
  });

  it("should render function arguments", async () => {
    const { helpText } = await setup({
      enclosingFunction: {
        name: "concat",
      },
    });

    // Wait for the async-formatted example so HighlightExpressionParts
    // settles before the test ends.
    await screen.findByText('concat([Last Name], ", ", [First Name])');

    const argumentsBlock = screen.getByTestId(
      "expression-helper-popover-arguments",
    );

    helpText?.args?.forEach(({ name, description }) => {
      expect(
        within(argumentsBlock).getByTestId(`arg-${name}-name`),
      ).toHaveTextContent(name);

      expect(
        within(argumentsBlock).getByTestId(`arg-${name}-description`) ?? "",
      ).toHaveTextContent(
        description?.replaceAll("`", "").replaceAll("$", "") ?? "",
      );
    });
  });

  it("should render the usage, description and arguments of lower", async () => {
    await setup({ enclosingFunction: { name: "lower" } });

    expect(
      screen.getByTestId("expression-helper-popover-structure"),
    ).toHaveTextContent("lower(value)");
    expect(
      screen.getByText("Returns the string of text in all lower case."),
    ).toBeInTheDocument();
    expect(
      within(
        screen.getByTestId("expression-helper-popover-arguments"),
      ).getByText("The column with values to convert to lower case."),
    ).toBeInTheDocument();
  });

  it("should render long examples on multiple lines", async () => {
    await setup({
      enclosingFunction: {
        name: "does-not-contain",
      },
    });

    await waitFor(() => {
      expect(screen.getByTestId("helptext-example")).toHaveTextContent(
        `
          doesNotContain(
            [Title],
            "Small",
            "Medium",
            "case-insensitive"
          )
        `
          // textContent collapses whitespace to a single space
          .replace(/\s+/g, " ")
          .trim(),
      );
    });
  });

  describe("Metabase links", () => {
    it("should show a help link when `show-metabase-links: true`", async () => {
      await setup({
        enclosingFunction: {
          name: "concat",
        },
        showMetabaseLinks: true,
      });

      // Wait for the async-formatted example so HighlightExpressionParts
      // settles before the test ends.
      await screen.findByText('concat([Last Name], ", ", [First Name])');

      expect(
        screen.getByRole("img", { name: "reference icon" }),
      ).toBeInTheDocument();
      expect(screen.getByText("Learn more")).toBeInTheDocument();
    });

    it("should show a help link when `show-metabase-links: false`", async () => {
      await setup({
        enclosingFunction: {
          name: "concat",
        },
        showMetabaseLinks: false,
      });

      // Wait for the async-formatted example so HighlightExpressionParts
      // settles before the test ends.
      await screen.findByText('concat([Last Name], ", ", [First Name])');

      expect(
        screen.getByRole("img", { name: "reference icon" }),
      ).toBeInTheDocument();
      expect(screen.getByText("Learn more")).toBeInTheDocument();
    });
  });
});
