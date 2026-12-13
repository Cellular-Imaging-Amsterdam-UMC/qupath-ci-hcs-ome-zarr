package qupath.ext.cihcs;

import com.bc.zarr.ZarrArray;
import com.bc.zarr.storage.FileSystemStore;
import com.google.gson.JsonNull;
import com.google.gson.JsonParser;
import io.airlift.compress.zstd.ZstdInputStream;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/** jzarr 0.4.2 reads Blosc but lacks the standalone numcodecs zstd codec. */
final class HcsZarr extends FileSystemStore {
    private final byte[] header;

    private HcsZarr(Path path, byte[] header) {
        super(path);
        this.header=header;
    }

    static boolean zstd(Path path) throws IOException {
        var meta=JsonParser.parseString(Files.readString(path.resolve(".zarray"))).getAsJsonObject();
        var codec=meta.get("compressor");
        return codec!=null && codec.isJsonObject() && "zstd".equals(codec.getAsJsonObject().get("id").getAsString());
    }

    static ZarrArray openArray(Path path) throws IOException {
        if(!zstd(path)) return ZarrArray.open(path);
        var meta=JsonParser.parseString(Files.readString(path.resolve(".zarray"))).getAsJsonObject();
        meta.add("compressor",JsonNull.INSTANCE);
        return ZarrArray.open(new HcsZarr(path,meta.toString().getBytes(StandardCharsets.UTF_8)));
    }

    @Override public InputStream getInputStream(String key) throws IOException {
        if (key.equals(".zarray")) return new ByteArrayInputStream(header);
        var stream=super.getInputStream(key);
        if (stream==null || key.startsWith(".")) return stream;
        return new ZstdInputStream(stream);
    }
}
