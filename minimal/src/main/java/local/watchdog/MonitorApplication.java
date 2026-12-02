package local.watchdog;

import java.nio.file.Path;
import java.util.Set;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.stereotype.Controller;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@SpringBootApplication
@Controller
public class MonitorApplication implements WebMvcConfigurer {
    private final Path frontend;

    public MonitorApplication(@Value("${monitor.frontend}") String frontend) {
        this.frontend = Path.of(frontend).toAbsolutePath().normalize();
    }

    public static void main(String[] args) {
        SpringApplication.run(MonitorApplication.class, args);
    }

    @Override
    public void addResourceHandlers(ResourceHandlerRegistry registry) {
        String location = frontend.toUri().toString();
        registry.addResourceHandler("/hbgpc/video/**")
                .addResourceLocations(location.endsWith("/") ? location : location + "/");
    }

    @GetMapping({"/", "/hbgpc/video", "/hbgpc/video/login", "/hbgpc/video/about"})
    public String redirectToMonitor() {
        return "redirect:/hbgpc/video/";
    }

    @GetMapping({"/hbgpc/video/", "/hbgpc/video/monitoring"})
    public String monitor() {
        return "forward:/hbgpc/video/index.html";
    }

    @Bean
    OncePerRequestFilter loopbackRequests(@Value("${server.port}") int port) {
        Set<String> hosts = Set.of("127.0.0.1:" + port, "localhost:" + port);
        return new OncePerRequestFilter() {
            @Override
            protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                            FilterChain chain) throws ServletException, IOException {
                String host = request.getHeader("Host");
                String origin = request.getHeader("Origin");
                String fetchSite = request.getHeader("Sec-Fetch-Site");
                boolean navigation = "document".equals(request.getHeader("Sec-Fetch-Dest"));
                if (host == null || !hosts.contains(host) || (origin != null && !origin.equals("http://" + host))
                        || ("cross-site".equals(fetchSite) && !navigation)) {
                    response.sendError(HttpServletResponse.SC_FORBIDDEN);
                    return;
                }
                response.setHeader("X-Frame-Options", "SAMEORIGIN");
                response.setHeader("X-Content-Type-Options", "nosniff");
                response.setHeader("Referrer-Policy", "no-referrer");
                chain.doFilter(request, response);
            }
        };
    }
}