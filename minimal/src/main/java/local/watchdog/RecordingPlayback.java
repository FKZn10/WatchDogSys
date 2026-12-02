package local.watchdog;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

@Service
class RecordingPlayback {
    private final String executable;

    RecordingPlayback(@Value("${monitor.ffmpeg:ffmpeg}") String executable) {
        this.executable = executable;
    }

    void writeMp4(URI source, OutputStream output) throws IOException {
        Process conversion = new ProcessBuilder(executable, "-nostdin", "-loglevel", "error",
                "-rw_timeout", "12000000", "-protocol_whitelist", "http,https,tcp,tls,crypto",
                "-re", "-i", source.toString(), "-map", "0:v:0", "-an", "-c:v", "libx264",
                "-preset", "ultrafast", "-threads", "2", "-pix_fmt", "yuv420p",
                "-g", "24", "-frag_duration", "500000",
                "-movflags", "+frag_keyframe+empty_moov+default_base_moof", "-f", "mp4", "pipe:1")
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start();
        try (InputStream stream = conversion.getInputStream()) {
            byte[] buffer = new byte[16384];
            int read;
            while ((read = stream.read(buffer)) >= 0) {
                output.write(buffer, 0, read);
                output.flush();
            }
        } finally {
            conversion.destroyForcibly();
        }
    }
}
