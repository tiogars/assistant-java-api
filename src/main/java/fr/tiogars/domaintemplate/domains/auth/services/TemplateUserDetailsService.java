package fr.tiogars.domaintemplate.domains.auth.services;

import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.stereotype.Service;

/** Loads only the deployment's configured account, never persisted user credentials. */
@Service
public class TemplateUserDetailsService implements UserDetailsService {

    private final ConfiguredAccountService account;

    TemplateUserDetailsService(ConfiguredAccountService account) {
        this.account = account;
    }

    @Override
    public UserDetails loadUserByUsername(String username) {
        if (!account.username().equals(username)) {
            throw new UsernameNotFoundException("Invalid credentials");
        }
        return org.springframework.security.core.userdetails.User.withUsername(username)
                .password(account.passwordHash()).roles("ADMIN", "USER").build();
    }
}