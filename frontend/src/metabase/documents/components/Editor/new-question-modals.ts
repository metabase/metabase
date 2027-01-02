import type { NewQuestionModals } from "metabase/rich_text_editing/tiptap/extensions/Command/types";

import { CreateNativeQuestionModal } from "../editor-extensions/CardEmbed/modals/CreateNativeQuestionModal";
import { CreateStructuredQuestionModal } from "../editor-extensions/CardEmbed/modals/CreateStructuredQuestionModal";

export const NEW_QUESTION_MODALS: NewQuestionModals = {
  notebook: CreateStructuredQuestionModal,
  native: CreateNativeQuestionModal,
};
