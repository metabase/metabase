import { registerVisualizations } from "metabase/visualizations/register";
import {
  getClickBehaviorSettings,
  getComputedSettings,
  getSettingsWidgets,
} from "metabase/viz-core";

registerVisualizations();

describe("settings framework", () => {
  const mockObject = "[mockObject]";

  describe("getComputedSettings", () => {
    it("should return stored settings for setting definitions", () => {
      const defs = { foo: {} };
      const stored = { foo: "foo" };
      const expected = { foo: "foo" };
      expect(getComputedSettings(defs, mockObject, stored)).toEqual(expected);
    });

    it("should not return stored settings for settings without setting definition", () => {
      const defs = {};
      const stored = { foo: "foo" };
      const expected = {};
      expect(getComputedSettings(defs, mockObject, stored)).toEqual(expected);
    });

    it("should use `getDefault` if no stored setting", () => {
      const defs = { foo: { getDefault: () => "foo" } };
      const stored = {};
      const expected = { foo: "foo" };
      expect(getComputedSettings(defs, mockObject, stored)).toEqual(expected);
    });

    it("should use `getValue` if provided", () => {
      const defs = { foo: { getValue: () => "bar" } };
      const stored = { foo: "foo" };
      const expected = { foo: "bar" };
      expect(getComputedSettings(defs, mockObject, stored)).toEqual(expected);
    });

    it("should use `getDefault` if `isValid` returns false", () => {
      const defs = { foo: { getDefault: () => "bar", isValid: () => false } };
      const stored = { foo: "foo" };
      const expected = { foo: "bar" };
      expect(getComputedSettings(defs, mockObject, stored)).toEqual(expected);
    });

    it("should use stored value if `isValid` returns true", () => {
      const defs = { foo: { default: "bar", isValid: () => true } };
      const stored = { foo: "foo" };
      const expected = { foo: "foo" };
      expect(getComputedSettings(defs, mockObject, stored)).toEqual(expected);
    });

    it("should compute readDependencies first if provided", () => {
      const getDefault = jest.fn().mockReturnValue("foo");
      const defs = {
        foo: { getDefault, readDependencies: ["bar"] },
        bar: { getDefault: () => "bar" },
      };
      const stored = {};
      const expected = { foo: "foo", bar: "bar" };
      expect(getComputedSettings(defs, mockObject, stored)).toEqual(expected);
      expect(getDefault.mock.calls[0]).toEqual([
        mockObject,
        { bar: "bar" },
        {},
      ]);
    });

    it("should pass the provided object to getDefault", () => {
      const getDefault = jest.fn().mockReturnValue("foo");
      const defs = { foo: { getDefault } };
      const stored = {};
      const expected = { foo: "foo" };
      expect(getComputedSettings(defs, mockObject, stored)).toEqual(expected);
      expect(getDefault.mock.calls[0]).toEqual([mockObject, {}, {}]);
    });
  });

  describe("getSettingsWidgets", () => {
    it("should return widget", () => {
      const defs = { foo: { title: "Foo", widget: "input" } };
      const stored = { foo: "foo" };
      const widgets = getSettingsWidgets(
        defs,
        stored,
        stored,
        mockObject,
        () => {},
      );
      expect(widgets).toMatchObject([
        {
          id: "foo",
          title: "Foo",
          hidden: false,
          props: {},
          value: "foo",
          set: true,
        },
      ]);
    });

    it("should ignore provided `hidden`", () => {
      const defs = { foo: { widget: "input", hidden: true } };
      const widgets = getSettingsWidgets(defs, {}, {}, mockObject, () => {});
      expect(widgets[0].hidden).toEqual(false);
    });

    it("should return hidden widget when `getHidden` returns true", () => {
      const getHidden = jest.fn().mockReturnValue(true);
      const defs = { foo: { widget: "input", getHidden } };
      const widgets = getSettingsWidgets(defs, {}, {}, mockObject, () => {});
      expect(widgets[0].hidden).toEqual(true);
      expect(getHidden.mock.calls).toEqual([[mockObject, {}, {}]]);
    });

    it("should ignore provided `props`", () => {
      const defs = { foo: { widget: "input", props: { hello: "world" } } };
      const widgets = getSettingsWidgets(defs, {}, {}, mockObject, () => {});
      expect(widgets[0].props).toEqual({});
    });

    it("should ignore provided `section`", () => {
      const defs = { foo: { widget: "input", section: "Display" } };
      const widgets = getSettingsWidgets(defs, {}, {}, mockObject, () => {});
      expect(widgets[0].section).toBeUndefined();
    });

    it("should ignore provided `value`", () => {
      const defs = { foo: { widget: "input", value: "hardcoded" } };
      const widgets = getSettingsWidgets(defs, {}, {}, mockObject, () => {});
      expect(widgets[0].value).toBeUndefined();
    });

    it("should resolve section via `getSection`", () => {
      const getSection = jest.fn().mockReturnValue("Display");
      const defs = { foo: { widget: "input", getSection } };
      const widgets = getSettingsWidgets(defs, {}, {}, mockObject, () => {});
      expect(widgets[0].section).toEqual("Display");
      expect(getSection.mock.calls).toEqual([[mockObject, {}, {}]]);
    });

    it("should resolve title via `getTitle`", () => {
      const getTitle = jest.fn().mockReturnValue("Bar");
      const defs = { foo: { title: "Foo", widget: "input", getTitle } };
      const widgets = getSettingsWidgets(defs, {}, {}, mockObject, () => {});
      expect(widgets[0].title).toEqual("Bar");
      expect(getTitle.mock.calls).toEqual([[mockObject, {}, {}]]);
    });

    it("should resolve hint via `getHint`", () => {
      const getHint = jest.fn().mockReturnValue("Bar");
      const defs = { foo: { hint: "Foo", widget: "input", getHint } };
      const widgets = getSettingsWidgets(defs, {}, {}, mockObject, () => {});
      expect(widgets[0].hint).toEqual("Bar");
      expect(getHint.mock.calls).toEqual([[mockObject, {}, {}]]);
    });

    it("should keep `hint` when `getHint` is not provided", () => {
      const defs = { foo: { hint: "Foo", widget: "input" } };
      const widgets = getSettingsWidgets(defs, {}, {}, mockObject, () => {});
      expect(widgets[0].hint).toEqual("Foo");
    });

    it("should compute props when `getProps` is provided", () => {
      const getProps = jest.fn().mockReturnValue({ hello: "world" });
      const defs = { foo: { widget: "input", getProps } };
      const widgets = getSettingsWidgets(defs, {}, {}, mockObject, () => {});
      expect(widgets[0].props).toEqual({ hello: "world" });
    });

    it("should call onChangeSettings with new value", () => {
      const defs = { foo: { widget: "input" } };
      const stored = { foo: "foo" };
      const onChangeSettings = jest.fn();
      const widgets = getSettingsWidgets(
        defs,
        stored,
        stored,
        mockObject,
        onChangeSettings,
      );
      widgets[0].onChange?.("bar");
      expect(onChangeSettings.mock.calls).toEqual([[{ foo: "bar" }]]);
    });
  });

  describe("getClickBehaviorSettings", () => {
    it("should clone only click_behavior from column_settings", () => {
      expect(
        getClickBehaviorSettings({
          column_settings: {
            col1: {
              click_behavior: { type: "action" },
              not_click_behavior: { type: "another stub" },
            },
          },
        }),
      ).toEqual({
        column_settings: { col1: { click_behavior: { type: "action" } } },
      });
    });

    it("should clone only click_behavior from root settings", () => {
      expect(
        getClickBehaviorSettings({
          click_behavior: { type: "stub" },
          not_click_behavior: { type: "another stub" },
        }),
      ).toEqual({
        click_behavior: { type: "stub" },
      });
    });

    it("should return an empty object if there are no click behaviors set", () => {
      expect(
        getClickBehaviorSettings({
          not_click_behavior: { type: "stub" },
          column_settings: {
            col1: {
              not_click_behavior: { type: "stub" },
            },
          },
        }),
      ).toEqual({});
    });
  });
});
