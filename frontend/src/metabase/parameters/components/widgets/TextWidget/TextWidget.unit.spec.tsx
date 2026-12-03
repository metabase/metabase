import userEvent from "@testing-library/user-event";
import { Suspense, startTransition, useState } from "react";

import { fireEvent, render, screen } from "__support__/ui";
import { defer } from "metabase/utils/promise";

import { TextWidget } from "./TextWidget";

const TextInputWithStateWrapper = ({
  value,
  onChange,
  focusChanged,
}: {
  value?: number | string;
  onChange?: (value: string | number | null) => void;
  focusChanged?: (focused: boolean) => void;
}) => {
  const [val, setVal] = useState<number | string | null>(value ?? "");
  return (
    <TextWidget
      value={val ?? ""}
      setValue={(value) => {
        setVal(value);
        onChange?.(value);
      }}
      focusChanged={focusChanged ?? jest.fn()}
    />
  );
};

describe("TextWidget", () => {
  it("should render correctly", () => {
    render(
      <TextWidget
        value={"Hello, world!"}
        setValue={jest.fn()}
        focusChanged={jest.fn()}
      ></TextWidget>,
    );
    expect(screen.getByRole("textbox")).toHaveValue("Hello, world!");
  });

  it("keeps the draft when a pending external value is discarded", async () => {
    const pending = defer<void>();
    const setValue = jest.fn();

    function PendingValue(): never {
      throw pending.promise;
    }

    function Editor() {
      const [isPreviewing, setIsPreviewing] = useState(false);
      const [isDiscarded, setIsDiscarded] = useState(false);
      const showPreview = isPreviewing && !isDiscarded;
      return (
        <>
          <button onClick={() => startTransition(() => setIsPreviewing(true))}>
            Load another value
          </button>
          <button onClick={() => setIsDiscarded(true)}>Cancel loading</button>
          <Suspense fallback={<div>Loading value</div>}>
            <TextWidget
              value={showPreview ? "Pending" : "Saved"}
              setValue={setValue}
              focusChanged={jest.fn()}
            />
            {showPreview && <PendingValue />}
          </Suspense>
        </>
      );
    }

    render(<Editor />);
    const input = screen.getByRole("textbox");
    fireEvent.change(input, { target: { value: "Draft" } });
    await userEvent.click(
      screen.getByRole("button", { name: "Load another value" }),
    );
    expect(input).toHaveValue("Draft");
    await userEvent.click(
      screen.getByRole("button", { name: "Cancel loading" }),
    );
    expect(input).toHaveValue("Draft");
  });

  it("replaces the draft when an external value is committed", () => {
    const props = { setValue: jest.fn(), focusChanged: jest.fn() };
    const { rerender } = render(<TextWidget {...props} value="Saved" />);
    const input = screen.getByRole("textbox");
    fireEvent.change(input, { target: { value: "Draft" } });
    expect(input).toHaveValue("Draft");

    rerender(<TextWidget {...props} value="Updated" />);
    expect(input).toHaveValue("Updated");
    expect(props.setValue).not.toHaveBeenCalled();
  });

  it("should accept editing", () => {
    render(
      <TextWidget
        value={""}
        setValue={jest.fn()}
        focusChanged={jest.fn()}
      ></TextWidget>,
    );

    fireEvent.change(screen.getByRole("textbox"), {
      target: { value: "Toucan McBird" },
    });
    expect(screen.getByRole("textbox")).toHaveValue("Toucan McBird");
  });

  it("should render a zero as an initial value", () => {
    render(
      <TextWidget value={0} setValue={jest.fn()} focusChanged={jest.fn()} />,
    );

    expect(screen.getByRole("textbox")).toHaveValue("0");
  });

  it("should accept zero as an input value", async () => {
    render(<TextInputWithStateWrapper />);

    const textbox = screen.getByRole("textbox");

    await userEvent.type(textbox, "0");
    expect(textbox).toHaveValue("0");
  });

  it("should keep zero value when pressing enter", async () => {
    render(<TextInputWithStateWrapper />);

    const textbox = screen.getByRole("textbox");

    await userEvent.type(textbox, "0{enter}");
    expect(textbox).toHaveValue("0");
  });

  it("should keep the full precision of a big integer", async () => {
    const onChangeSpy = jest.fn();

    render(<TextInputWithStateWrapper onChange={onChangeSpy} />);

    const textbox = screen.getByRole("textbox");

    await userEvent.type(textbox, "9223372036854775807{enter}");

    expect(textbox).toHaveValue("9223372036854775807");
    expect(onChangeSpy).toHaveBeenCalledWith("9223372036854775807");
  });

  it("should not call setValue twice when pressing enter", async () => {
    const onChangeSpy = jest.fn();

    render(<TextInputWithStateWrapper onChange={onChangeSpy} />);

    const textbox = screen.getByRole("textbox");

    await userEvent.type(textbox, "0{enter}");

    expect(onChangeSpy).toHaveBeenCalledTimes(1);
  });

  it("should not call handlers when pressing `esc`", async () => {
    const onChangeSpy = jest.fn();
    const focusChangedSpy = jest.fn();

    render(
      <TextInputWithStateWrapper
        onChange={onChangeSpy}
        focusChanged={focusChangedSpy}
      />,
    );

    const textbox = screen.getByRole("textbox");

    await userEvent.type(textbox, "Foo{esc}");

    expect(onChangeSpy).toHaveBeenCalledTimes(0);
    expect(focusChangedSpy).not.toHaveBeenCalledWith(false);
  });
});
