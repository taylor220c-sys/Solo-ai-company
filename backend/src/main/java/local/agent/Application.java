package local.agent;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.security.autoconfigure.UserDetailsServiceAutoConfiguration;

@SpringBootApplication(exclude = UserDetailsServiceAutoConfiguration.class)
public class Application {

    public static void main(String[] args) {
        var context = SpringApplication.run(Application.class, args);
        if (context.getEnvironment().matchesProfiles("migrate")) {
            context.close();
        }
    }
}
