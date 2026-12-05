package lucasslf.battle_service.domain;

import org.springframework.data.annotation.PersistenceCreator;

import java.net.URL;
import java.util.UUID;

public class Robot {
    private UUID id;
    private String name;
    private String url;
    // Slice 3: SHA-256 recorded by robot-service at upload; null
    // for legacy robots/events without a recorded hash.
    private String jarSha256;


    public Robot(UUID id, String name, String url) {
        this(id, name, url, null);
    }

    // PersistenceCreator: Robot is a Mongo document; with two
    // constructors Spring Data needs to know which one to use.
    @PersistenceCreator
    public Robot(UUID id, String name, String url, String jarSha256) {
        this.id = id;
        this.name = name;
        this.url = url;
        this.jarSha256 = jarSha256;
    }

    public UUID getId() {
        return id;
    }

    public String getName() {
        return name;
    }

    public String getUrl() {
        return url;
    }

    public String getJarSha256() {
        return jarSha256;
    }

    public String getFileName(){
        return url.substring(url.lastIndexOf('/')+1);
    }

    public String getRobocodeName(){
        return getFileName().substring(0, getFileName().indexOf('_'));
    }

    @Override
    public String toString() {
        return "Robot{" +
                "id=" + id +
                ", name='" + name + '\'' +
                ", url='" + url + '\'' +
                '}';
    }
}
