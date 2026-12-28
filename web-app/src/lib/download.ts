// The original files, saved on the device under the moment they were taken.
import { toast } from "../ui/kit";
import type { ApiClient, Media } from "./api-client";
import { runPooled } from "./faces";
import { fileName } from "./file-name";
import { plural } from "./format";

export async function downloadOriginals(api: ApiClient, medias: Media[]) {
  toast(medias.length === 1 ? "Downloading the original" : `Downloading ${plural(medias.length, "original")}`);
  const failed = await runPooled(
    medias,
    async (media) => {
      const file = await api.mediaOriginal(media.accessKey);
      const link = document.createElement("a");
      link.href = URL.createObjectURL(file);
      link.download = fileName(media, file.type);
      link.click();
      setTimeout(() => URL.revokeObjectURL(link.href), 60_000);
    },
    1
  );
  if (failed.length > 0) toast(medias.length === 1 ? "The original was not downloaded" : `${plural(failed.length, "original was", "originals were")} not downloaded`, { bad: true });
}
