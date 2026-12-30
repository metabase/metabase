export type ModalName = null | "collection" | "action" | "upgrade";

export type ModalState<TProps = Record<string, unknown>> = {
  id: ModalName;
  props: TProps | null;
};
