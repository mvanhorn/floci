package io.floci.aws.services.apigatewayv2;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.quarkus.test.junit.mockito.InjectSpy;
import io.restassured.http.ContentType;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * With IAM enforcement on, a WebSocket Lambda integration without {@code credentialsArn} invokes the
 * function only when the function policy allows apigateway.amazonaws.com to, for the route's
 * execute-api ARN in the function's Region. One with {@code credentialsArn} invokes as that role,
 * which has to trust API Gateway and be allowed to invoke the function.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class WebSocketLambdaPermissionIntegrationTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String OTHER_REGION = "us-west-2";
    private static final String PROXY_RESPONSE = "{\"statusCode\":200,\"body\":\"invoked\"}";

    @InjectSpy
    LambdaService lambdaService;

    @TestHTTPResource("/")
    URI baseUri;

    @RegisterExtension
    final PartitionCleanup roleCleanup = new PartitionCleanup();

    private final Deque<Release> cleanup = new ArrayDeque<>();
    private final WebSocketTestSupport.MultiMessageCapture capture = new WebSocketTestSupport.MultiMessageCapture();
    private String apiId;
    private WebSocket socket;

    @BeforeEach
    void setUp() {
        clearInvocations(lambdaService);
        doReturn(new InvokeResult(200, null, PROXY_RESPONSE.getBytes(StandardCharsets.UTF_8), null, "req"))
                .when(lambdaService).invokeTarget(any(), any(), any(), eq(InvocationType.RequestResponse));

        apiId = create("/v2/apis", Map.of("name", "ws-lambda-permission", "protocolType", "WEBSOCKET",
                "routeSelectionExpression", "$request.body.action"), "apiId");
        create("/v2/apis/" + apiId + "/stages", Map.of("stageName", "dev"), "stageName");
    }

    /**
     * Runs every release step even when an earlier one fails, and fails the teardown naming each
     * resource it could not release, so a leak is never dropped silently.
     */
    @AfterEach
    void tearDown() {
        List<String> leftovers = new ArrayList<>();
        List<Throwable> causes = new ArrayList<>();
        if (socket != null && !socket.isOutputClosed()) {
            WebSocket open = socket;
            release(leftovers, causes, "socket to API " + apiId, () -> {
                try {
                    open.sendClose(WebSocket.NORMAL_CLOSURE, "done").get(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            });
        }
        if (apiId != null) {
            String api = apiId;
            release(leftovers, causes, "API " + api,
                    () -> signed("apigateway").when().delete("/v2/apis/" + api).then().statusCode(204));
        }
        while (!cleanup.isEmpty()) {
            Release step = cleanup.pop();
            release(leftovers, causes, step.what(), step.action());
        }
        if (!leftovers.isEmpty()) {
            AssertionError reported = new AssertionError("teardown could not release: " + leftovers);
            causes.forEach(reported::addSuppressed);
            throw reported;
        }
    }

    private static void release(List<String> leftovers, List<Throwable> causes, String what, Runnable action) {
        try {
            action.run();
        } catch (RuntimeException | AssertionError e) {
            leftovers.add(what);
            causes.add(e);
        }
    }

    private record Release(String what, Runnable action) {
    }

    @Test
    void proxyIntegrationToAFunctionWithoutAPolicyAnswersInternalServerError() throws Exception {
        String functionArn = createFunction("no-policy-" + suffix());
        proxyRoute("$default", functionArn, null);

        assertInternalServerError();
        verify(lambdaService, never()).invokeTarget(any(), any(), any(), any());
    }

    @Test
    void proxyIntegrationGrantedForTheRouteInvokesTheFunction() throws Exception {
        String functionArn = createFunction("granted-" + suffix());
        proxyRoute("$default", functionArn, null);
        addPermission(functionArn, sourceArn(REGION, apiId, "dev/$default"));

        assertEquals("invoked", sendAndAwaitReply());
        verify(lambdaService).invokeTarget(any(), eq(functionArn), any(), eq(InvocationType.RequestResponse));
    }

    @Test
    void grantForAnotherApiDoesNotCoverThisOne() throws Exception {
        String functionArn = createFunction("other-api-" + suffix());
        proxyRoute("$default", functionArn, null);
        addPermission(functionArn, sourceArn(REGION, "otherapi", "*"));

        assertInternalServerError();
        verify(lambdaService, never()).invokeTarget(any(), any(), any(), any());
    }

    @Test
    void nonProxyIntegrationWithoutAPolicyIsRefused() throws Exception {
        String functionArn = createFunction("non-proxy-" + suffix());
        awsRoute("$default", functionArn, null, "{\"wrapped\":$input.body}", "{\"relayed\":$input.json('$.body')}");

        assertInternalServerError();
        verify(lambdaService, never()).invokeTarget(any(), any(), any(), any());
    }

    @Test
    void nonProxyIntegrationGrantedForTheRouteInvokesWithTransformedPayload() throws Exception {
        String functionArn = createFunction("non-proxy-granted-" + suffix());
        awsRoute("$default", functionArn, null, "{\"wrapped\":$input.body}", "{\"relayed\":$input.json('$.body')}");
        addPermission(functionArn, sourceArn(REGION, apiId, "dev/$default"));

        assertEquals("{\"relayed\":\"invoked\"}", sendAndAwaitReply());
        ArgumentCaptor<byte[]> payload = ArgumentCaptor.forClass(byte[].class);
        verify(lambdaService).invokeTarget(any(), eq(functionArn), payload.capture(),
                eq(InvocationType.RequestResponse));
        assertEquals("{\"wrapped\":{\"action\":\"x\"}}", new String(payload.getValue(), StandardCharsets.UTF_8));
    }

    @Test
    void crossRegionFunctionIsAuthorizedInTheFunctionsRegion() throws Exception {
        String functionArn = createFunction(OTHER_REGION, "cross-region-" + suffix());
        proxyRoute("$default", functionArn, null);
        addPermission(functionArn, sourceArn(OTHER_REGION, apiId, "dev/$default"));

        assertEquals("invoked", sendAndAwaitReply());
        verify(lambdaService).invokeTarget(any(), eq(functionArn), any(), eq(InvocationType.RequestResponse));
    }

    @Test
    void crossRegionGrantInTheApisRegionDoesNotCoverTheCall() throws Exception {
        String functionArn = createFunction(OTHER_REGION, "api-region-" + suffix());
        proxyRoute("$default", functionArn, null);
        addPermission(functionArn, sourceArn(REGION, apiId, "dev/$default"));

        assertInternalServerError();
        verify(lambdaService, never()).invokeTarget(any(), any(), any(), any());
    }

    @Test
    void refusedInvokeOnConnectRefusesTheUpgrade() {
        String functionArn = createFunction("connect-" + suffix());
        proxyRoute("$connect", functionArn, null);

        assertThrows(ExecutionException.class, this::connect);
        verify(lambdaService, never()).invokeTarget(any(), any(), any(), any());
    }

    @Test
    void roleAllowedToInvokeInvokesWithoutAFunctionPolicy() throws Exception {
        String functionArn = createFunction("role-" + suffix());
        String role = createRole("apigateway.amazonaws.com", rolePolicy("lambda:InvokeFunction", functionArn));
        proxyRoute("$default", functionArn, role);

        assertEquals("invoked", sendAndAwaitReply());
        verify(lambdaService).invokeTarget(any(), eq(functionArn), any(), eq(InvocationType.RequestResponse));
    }

    @Test
    void missingRoleIsRefused() throws Exception {
        String functionArn = createFunction("missing-role-" + suffix());
        proxyRoute("$default", functionArn, "arn:aws:iam::" + ACCOUNT + ":role/missing");

        assertInternalServerError();
        verify(lambdaService, never()).invokeTarget(any(), any(), any(), any());
    }

    @Test
    void roleThatDoesNotTrustApiGatewayIsRefused() throws Exception {
        String functionArn = createFunction("wrong-trust-" + suffix());
        String role = createRole("lambda.amazonaws.com", rolePolicy("lambda:InvokeFunction", functionArn));
        proxyRoute("$default", functionArn, role);

        assertInternalServerError();
        verify(lambdaService, never()).invokeTarget(any(), any(), any(), any());
    }

    @Test
    void roleWithoutAPermissionIsRefusedWhateverTheFunctionPolicyGrantsApiGateway() throws Exception {
        String functionArn = createFunction("role-no-perm-" + suffix());
        String role = createRole("apigateway.amazonaws.com", rolePolicy("lambda:GetFunction", functionArn));
        proxyRoute("$default", functionArn, role);
        addPermission(functionArn, sourceArn(REGION, apiId, "dev/$default"));

        assertInternalServerError();
        verify(lambdaService, never()).invokeTarget(any(), any(), any(), any());
    }

    @Test
    void stageVariableInTheRoleIsSubstituted() throws Exception {
        String functionArn = createFunction("stage-var-role-" + suffix());
        String role = createRole("apigateway.amazonaws.com", rolePolicy("lambda:InvokeFunction", functionArn));
        signed("apigateway").contentType(ContentType.JSON)
                .body(Map.of("stageVariables", Map.of("role", role.substring(role.lastIndexOf('/') + 1))))
                .when().patch("/v2/apis/" + apiId + "/stages/dev").then().statusCode(200);
        proxyRoute("$default", functionArn, "arn:aws:iam::" + ACCOUNT + ":role/${stageVariables.role}");

        assertEquals("invoked", sendAndAwaitReply());
        verify(lambdaService).invokeTarget(any(), eq(functionArn), any(), eq(InvocationType.RequestResponse));
    }

    private void assertInternalServerError() throws Exception {
        String reply = sendAndAwaitReply();
        assertEquals("Internal server error", MAPPER.readTree(reply).path("message").asString());
    }

    private String sendAndAwaitReply() throws Exception {
        connect();
        socket.sendText("{\"action\":\"x\"}", true).join();
        String reply = capture.getNextMessage(10, TimeUnit.SECONDS);
        assertNotNull(reply, "no reply on the connection");
        return reply;
    }

    private void connect() throws Exception {
        socket = WebSocketTestSupport.connectWebSocket(baseUri, apiId, "dev", capture);
    }

    private void proxyRoute(String routeKey, String functionArn, String credentialsArn) {
        Map<String, Object> integration = new HashMap<>(Map.of(
                "integrationType", "AWS_PROXY",
                "integrationMethod", "POST",
                "integrationUri", integrationUri(functionArn)));
        if (credentialsArn != null) {
            integration.put("credentialsArn", credentialsArn);
        }
        createRoute(routeKey, integration, !"$connect".equals(routeKey));
    }

    private void awsRoute(String routeKey, String functionArn, String credentialsArn,
                          String requestTemplate, String responseTemplate) {
        Map<String, Object> integration = new HashMap<>(Map.of(
                "integrationType", "AWS",
                "integrationMethod", "POST",
                "integrationUri", integrationUri(functionArn),
                "templateSelectionExpression", "$default",
                "requestTemplates", Map.of("$default", requestTemplate),
                "responseTemplates", Map.of("$default", responseTemplate)));
        if (credentialsArn != null) {
            integration.put("credentialsArn", credentialsArn);
        }
        createRoute(routeKey, integration, true);
    }

    private void createRoute(String routeKey, Map<String, Object> integration, boolean withRouteResponse) {
        String integrationId = create("/v2/apis/" + apiId + "/integrations", integration, "integrationId");
        Map<String, Object> route = new HashMap<>(
                Map.of("routeKey", routeKey, "target", "integrations/" + integrationId));
        if (withRouteResponse) {
            route.put("routeResponseSelectionExpression", "$default");
        }
        create("/v2/apis/" + apiId + "/routes", route, "routeId");
    }

    private String createFunction(String name) {
        return createFunction(REGION, name);
    }

    private String createFunction(String region, String name) {
        lambda(region)
                .body("""
                        {"FunctionName":"%s","Runtime":"nodejs20.x","Handler":"index.handler",
                         "Role":"arn:aws:iam::%s:role/lambda-role"}""".formatted(name, ACCOUNT))
                .when()
                .post("/2015-03-31/functions")
                .then()
                .statusCode(201);
        cleanup.push(new Release("function " + region + "/" + name,
                () -> lambda(region).delete("/2015-03-31/functions/{name}", name).then().statusCode(204)));
        return "arn:aws:lambda:" + region + ":" + ACCOUNT + ":function:" + name;
    }

    private static void addPermission(String functionArn, String sourceArn) {
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("StatementId", "s-" + suffix());
        request.put("Action", "lambda:InvokeFunction");
        request.put("Principal", "apigateway.amazonaws.com");
        request.put("SourceArn", sourceArn);
        lambda(AwsArnUtils.parse(functionArn).region()).body(request)
                .post("/2015-03-31/functions/{name}/policy", functionArn).then().statusCode(201);
    }

    private String createRole(String service, String policy) {
        return EnforcementFixtures.createRole(roleCleanup, baseUri.getPort(), ACCOUNT, "/",
                "integration-" + suffix(), """
                        {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                          "Principal":{"Service":"%s"},"Action":"sts:AssumeRole"}]}""".formatted(service), policy);
    }

    private static String rolePolicy(String action, String resource) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":["
                + EnforcementFixtures.statement("Allow", action, resource) + "]}";
    }

    private static String integrationUri(String functionArn) {
        return "arn:aws:apigateway:" + REGION + ":lambda:path/2015-03-31/functions/" + functionArn + "/invocations";
    }

    private static String sourceArn(String region, String apiId, String path) {
        return "arn:aws:execute-api:" + region + ":" + ACCOUNT + ":" + apiId + "/" + path;
    }

    private static String suffix() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    private static String create(String path, Map<String, Object> body, String idMember) {
        return signed("apigateway").contentType(ContentType.JSON).body(body)
                .when().post(path)
                .then().statusCode(201)
                .extract().path(idMember);
    }

    private static RequestSpecification lambda(String region) {
        return signed("lambda", region).contentType(ContentType.JSON);
    }

    private static RequestSpecification signed(String service) {
        return signed(service, REGION);
    }

    private static RequestSpecification signed(String service, String region) {
        return given().header("Authorization", EnforcementFixtures.auth(ACCOUNT, region, service));
    }
}
