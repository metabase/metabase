import { configureStore } from "@reduxjs/toolkit";

import { closeModal, modal, setOpenModal, setOpenModalWithProps } from "./ui";

describe("metabase/redux/ui", () => {
  const createMockStore = () => {
    return configureStore({
      reducer: { modal },
    });
  };

  describe("setOpenModal", () => {
    it("should set the modal id and clear props", () => {
      const store = createMockStore();

      store.dispatch(setOpenModal("collection"));

      expect(store.getState().modal).toEqual({
        id: "collection",
        props: null,
      });
    });
  });

  describe("closeModal", () => {
    it("should clear the modal state", () => {
      const store = createMockStore();

      store.dispatch(setOpenModal("collection"));
      store.dispatch(closeModal());

      expect(store.getState().modal).toEqual({
        id: null,
        props: null,
      });
    });
  });

  describe("setOpenModalWithProps", () => {
    it("should set the modal id and props", () => {
      const store = createMockStore();
      const props = { dashboardId: 123, title: "My Dashboard" };

      store.dispatch(setOpenModalWithProps({ id: "collection", props }));

      expect(store.getState().modal).toEqual({
        id: "collection",
        props,
      });
    });

    it("should handle null props", () => {
      const store = createMockStore();

      store.dispatch(setOpenModalWithProps({ id: "collection", props: null }));

      expect(store.getState().modal).toEqual({
        id: "collection",
        props: null,
      });
    });

    it("should handle undefined props", () => {
      const store = createMockStore();

      store.dispatch(setOpenModalWithProps({ id: "collection" }));

      expect(store.getState().modal).toEqual({
        id: "collection",
        props: null,
      });
    });

    describe("validation", () => {
      it("should throw an error when props contain non-serializable values in development", () => {
        const store = createMockStore();
        const props = { callback: () => {} };

        expect(() => {
          store.dispatch(setOpenModalWithProps({ id: "collection", props }));
        }).toThrow("Modal props must be serializable");
      });
    });
  });
});
