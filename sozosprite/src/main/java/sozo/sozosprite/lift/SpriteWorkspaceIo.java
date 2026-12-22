package sozo.sozosprite.lift;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import sozo.sozosprite.ir.SpriteIr.ActorSprite;
import sozo.sozosprite.ir.SpriteIr.SpritePackManifest;

/** Generic workspace directory layout and JSON/Aseprite I/O for canonical SozoSprite workspaces. */
public final class SpriteWorkspaceIo {
  public static final String ACTORS_DIR = "actors";
  public static final String PACKS_DIR = "packs";
  public static final String FRAMES_DIR = "frames";
  public static final String ACTOR_FILE = "actor.sprite.json";

  private SpriteWorkspaceIo() {}

  public static ActorSprite loadActor(Path actorDir) throws IOException {
    return SpriteActorJson.readActor(actorDir.resolve(ACTOR_FILE));
  }

  public static SpritePackManifest loadPack(Path packFile) throws IOException {
    return SpriteActorJson.readPack(packFile);
  }

  public static void exportAseprite(Path actorDir, Path outAseprite) throws IOException {
    byte[] bytes = AsepriteBridge.encode(loadActor(actorDir), actorDir);
    Path parent = outAseprite.toAbsolutePath().normalize().getParent();
    if (parent != null) {
      Files.createDirectories(parent);
    }
    Files.write(outAseprite, bytes);
  }

  public static ActorSprite importAseprite(Path inAseprite, Path actorDir) throws IOException {
    ActorSprite updated =
        AsepriteBridge.importInto(loadActor(actorDir), actorDir, Files.readAllBytes(inAseprite));
    SpriteActorJson.writeActor(actorDir.resolve(ACTOR_FILE), updated);
    return updated;
  }
}
