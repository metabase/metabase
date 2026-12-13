export type ModalName =
  | null
  | "collection"
  | "action"
  | "help"
  | "upgrade";

export type ModalState<TProps = Record<string, unknown>> = {
  id: ModalName;
  props: TProps | null;
};
