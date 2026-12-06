package fr.tiogars.domaintemplate.api.ai;

import java.util.Map;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import fr.tiogars.domaintemplate.api.support.Access;
import fr.tiogars.domaintemplate.api.support.Body;
import fr.tiogars.domaintemplate.api.support.Http;
import fr.tiogars.domaintemplate.api.support.Reauth;
import io.swagger.v3.oas.annotations.Operation;
import jakarta.servlet.http.HttpServletRequest;
import tools.jackson.databind.JsonNode;

/** Private Mistral settings of the authenticated account, protected by session and CSRF. */
@RestController
@RequestMapping("/api/v1/me/ai/mistral")
public class MistralSettingsController {
    private final MistralCredentials credentials;
    private final MistralChat chat;
    private final Access access;

    public MistralSettingsController(MistralCredentials credentials, MistralChat chat, Access access) {
        this.credentials = credentials;
        this.chat = chat;
        this.access = access;
    }

    @Operation(summary = "Mon paramétrage Mistral", description = "Métadonnées uniquement, jamais la clé.")
    @GetMapping
    public ResponseEntity<Map<String, Object>> get() {
        return Http.ok(credentials.get());
    }

    @Operation(summary = "Remplacer ma clé Mistral", description = "api_key et model ; If-Match et "
            + "authentification récente requis. Aucun appel au fournisseur.")
    @PutMapping
    public ResponseEntity<Map<String, Object>> save(@RequestHeader(value = "If-Match", required = false) String etag,
            @RequestBody(required = false) JsonNode body, HttpServletRequest request) {
        access.account();
        Reauth.require(request);
        return Http.ok(credentials.save(Http.ifMatch(etag), body));
    }

    @Operation(summary = "Supprimer ma clé Mistral", description = "Ne révoque pas la clé chez Mistral ; "
            + "If-Match et authentification récente requis.")
    @DeleteMapping
    public ResponseEntity<Map<String, Object>> delete(@RequestHeader(value = "If-Match", required = false) String etag,
            HttpServletRequest request) {
        access.account();
        Reauth.require(request);
        return Http.ok(credentials.delete(Http.ifMatch(etag)));
    }

    @Operation(summary = "Tester ma clé Mistral enregistrée", description = "Vérifie l'accès à la liste des modèles "
            + "sans transmettre de discussion ni générer de texte. Authentification récente requise.")
    @PostMapping("/test")
    public ResponseEntity<Map<String, Object>> test(@RequestBody(required = false) JsonNode body,
            HttpServletRequest request) {
        Access.Actor actor = access.account();
        Reauth.require(request);
        Body.of(body);
        return Http.ok(chat.test(actor.accountId()));
    }
}
