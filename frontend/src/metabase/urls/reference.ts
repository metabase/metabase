import type { FieldId, SegmentId } from "metabase-types/api";

import { appendNameSlug } from "./utils";

export function referenceSegments() {
  return "/reference/segments";
}

export type ReferenceSegmentOpts = {
  id: SegmentId;
  name?: string;
};

export function referenceSegment({ id, name }: ReferenceSegmentOpts) {
  return `${referenceSegments()}/${appendNameSlug(id, name)}`;
}

export type ReferenceSegmentFieldsOpts = {
  id: SegmentId;
  name?: string;
};

export function referenceSegmentFields({
  id,
  name,
}: ReferenceSegmentFieldsOpts) {
  return `${referenceSegment({ id, name })}/fields`;
}

export type ReferenceSegmentFieldOpts = {
  id: SegmentId;
  name?: string;
};

export function referenceSegmentField(
  { id, name }: ReferenceSegmentFieldOpts,
  fieldId: FieldId,
) {
  return `${referenceSegmentFields({ id, name })}/${fieldId}`;
}

export type ReferenceSegmentQuestionsOpts = {
  id: SegmentId;
  name?: string;
};

export function referenceSegmentQuestions({
  id,
  name,
}: ReferenceSegmentQuestionsOpts) {
  return `${referenceSegment({ id, name })}/questions`;
}

export type ReferenceSegmentRevisionsOpts = {
  id: SegmentId;
  name?: string;
};

export function referenceSegmentRevisions({
  id,
  name,
}: ReferenceSegmentRevisionsOpts) {
  return `${referenceSegment({ id, name })}/revisions`;
}
