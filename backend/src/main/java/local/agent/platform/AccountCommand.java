package local.agent.platform;

import java.io.Console;
import java.util.Arrays;

import local.agent.platform.service.AccountService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.CommandLineRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Component
@Profile("accounts")
@ConditionalOnProperty(name = "account.action")
class AccountCommand implements CommandLineRunner {
    private final AccountService accounts;
    private final String action;
    private final String username;

    AccountCommand(AccountService accounts, @Value("${account.action}") String action,
            @Value("${account.username}") String username) {
        this.accounts = accounts;
        this.action = action;
        this.username = username;
    }

    @Override
    public void run(String... args) {
        Console console = System.console();
        if (console == null || !console.isTerminal()) {
            throw new IllegalStateException("需要交互终端，账号未修改");
        }
        if (!action.equals("init-admin") && !action.equals("reset-password")) {
            throw new IllegalArgumentException("未知账号操作");
        }
        char[] password = console.readPassword("Temporary password: ");
        char[] confirm = null;
        try {
            confirm = console.readPassword("Confirm password: ");
            if (password == null || !Arrays.equals(password, confirm)) {
                throw new IllegalArgumentException("密码输入不一致，账号未修改");
            }
            if (action.equals("init-admin")) {
                accounts.initializeAdmin(username, new String(password));
            } else {
                accounts.resetPassword(username, new String(password));
            }
            console.printf("Account updated. Password change required at next login.%n");
        } finally {
            if (password != null) Arrays.fill(password, '\0');
            if (confirm != null) Arrays.fill(confirm, '\0');
        }
    }
}
