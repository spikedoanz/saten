export type DeletableModelKind = "ocr";

export interface DeleteModelConfirmCopy {
  title: string;
  body: string;
  cancelLabel: string;
  confirmLabel: string;
}

export function formatDeleteMegabytes(bytes: number): string {
  if (!Number.isFinite(bytes) || bytes <= 0) return "";
  return `${Math.max(1, Math.round(bytes / (1024 * 1024)))} MB`;
}

export function deleteModelActionLabel(bytes: number): string {
  const size = formatDeleteMegabytes(bytes);
  return size === "" ? "Delete" : `Delete (${size})`;
}

export function deleteModelDownloadLabel(bytes: number): string {
  const size = formatDeleteMegabytes(bytes);
  return size === "" ? "Delete download" : `Delete download (${size})`;
}

export function deleteModelConfirmCopy(
  kind: DeletableModelKind,
  bytes: number,
): DeleteModelConfirmCopy {
  const title = kind === "ocr" ? "Delete Enhanced text recognition model?" : "Delete model?";
  const size = formatDeleteMegabytes(bytes);
  const body =
    size === ""
      ? "You can download it again later."
      : `Frees ${size}. You can download it again later.`;
  return {
    title,
    body,
    cancelLabel: "Cancel",
    confirmLabel: "Delete",
  };
}
