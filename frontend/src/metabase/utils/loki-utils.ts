export const openImageBlobOnStorybook = ({
  canvas,
  blob,
}: {
  canvas: HTMLCanvasElement;
  blob: Blob;
}) => {
  const root = document.querySelector("#storybook-root");
  if (!root) {
    return;
  }

  const imgElement = document.createElement("img");
  const objectUrl = URL.createObjectURL(blob);
  // scale to /2 to compensate `scale:2` in html2canvas
  imgElement.width = canvas.width / 2;
  imgElement.height = canvas.height / 2;

  const cleanup = () => {
    imgElement.removeEventListener("load", onImageReady);
    imgElement.removeEventListener("error", cleanup);
    URL.revokeObjectURL(objectUrl);
  };

  // Loki must not capture the screenshot before the current image renders.
  const onImageReady = () => {
    cleanup();
    if (imgElement.parentElement !== root) {
      return;
    }
    const imageDownloaded = document.createElement("div");
    imageDownloaded.setAttribute("data-testid", "image-downloaded");
    root.appendChild(imageDownloaded);
    document.body.style.height = "initial";
  };

  imgElement.addEventListener("load", onImageReady);
  imgElement.addEventListener("error", cleanup);
  root.replaceChildren(imgElement);
  imgElement.src = objectUrl;
  if (imgElement.complete && imgElement.naturalWidth > 0) {
    onImageReady();
  }
};
