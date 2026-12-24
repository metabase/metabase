/**
 * Loads the troubleshooting chat, for `useRetryableLazy`.
 *
 * The plugin registry holds the troubleshooting chat from boot. The chat
 * reaches the prompt editor, and through it the whole tiptap and prosemirror
 * stack, so it loads in its own chunk when an admin opens Admin > Help.
 */
export const loadDoctorChat = () =>
  import(/* webpackChunkName: "metabot-doctor-chat" */ "./DoctorChat").then(
    ({ DoctorChat }) => ({ default: DoctorChat }),
  );
