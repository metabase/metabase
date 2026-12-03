import { useEffect } from "react";

import { act, fireEvent } from "__support__/ui";

import { reactNodeToHtmlString } from "./react-to-html";

describe("reactNodeToHtmlString", () => {
  it("releases document listeners installed by the temporary React tree", () => {
    const onClick = jest.fn<void, [MouseEvent]>();
    function WithDocumentListener() {
      useEffect(() => {
        document.addEventListener("click", onClick);
        return () => document.removeEventListener("click", onClick);
      }, []);
      return <span>Converted content</span>;
    }

    try {
      let html = "";
      act(() => {
        html = reactNodeToHtmlString(<WithDocumentListener />);
      });
      expect(html).toBe("<span>Converted content</span>");

      fireEvent.click(document);
      expect(onClick).not.toHaveBeenCalled();
    } finally {
      document.removeEventListener("click", onClick);
    }
  });

  it("should render a html string given a react node", () => {
    const node = <div>Hello, world!</div>;
    // The helper renders through `createRoot` and `flushSync`, so the render
    // it performs belongs inside act().
    let html = "";
    act(() => {
      html = reactNodeToHtmlString(node);
    });

    expect(html).toBe("<div>Hello, world!</div>");
  });
});
