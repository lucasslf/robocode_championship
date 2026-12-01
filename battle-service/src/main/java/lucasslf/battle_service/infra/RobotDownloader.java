package lucasslf.battle_service.infra;

import lucasslf.battle_service.domain.Robot;

import java.io.FileOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URL;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.channels.ReadableByteChannel;
import java.nio.file.Files;
import java.nio.file.Paths;

public class RobotDownloader {

    public static final String BASE_DIR = "robots";

    public static void downloadRobot(Robot robot){

        String fileName = BASE_DIR+"/"+robot.getFileName();

        try {
            // The directory used to be assumed to exist: in compose it is
            // a mounted volume, but anywhere else the FileOutputStream
            // below threw FileNotFoundException and the jar was silently
            // never downloaded.
            Files.createDirectories(Paths.get(BASE_DIR));
            System.out.println("Downloading");
            System.out.println(fileName);
            System.out.println(robot.getUrl());
            URL url = new URL(robot.getUrl().replace("localhost", "robot-service"));

            ReadableByteChannel readableByteChannel = Channels.newChannel(url.openStream());
            FileOutputStream fileOutputStream = new FileOutputStream(fileName);
            FileChannel fileChannel = fileOutputStream.getChannel();
            fileChannel.transferFrom(readableByteChannel, 0, Long.MAX_VALUE);
        }catch (IOException ex){
            // Fail loudly instead of swallowing the error: the caller
            // (RobotService) decides whether a failed download is fatal.
            // The cause is preserved so the failure is diagnosable.
            throw new UncheckedIOException(
                    "Failed to download robot " + robot.getFileName()
                            + " from " + robot.getUrl(), ex);
        }
    }

}
