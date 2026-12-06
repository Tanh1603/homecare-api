package com.homecare.notification.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;

import static org.mockito.Mockito.when;

import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import com.homecare.common.event.DomainEventContracts;
import com.homecare.notification.dto.NotificationDtos.NotificationResponse;

import tools.jackson.databind.ObjectMapper;

@SpringBootTest
@ActiveProfiles("test")
class LifecycleNotificationConsumerTest {

    @Autowired
    private DomainEventConsumer consumer;

    @Autowired
    private NotificationInboxService inboxService;

    @Autowired
    private ObjectMapper objectMapper;

    @Test
    void consumesLifecycleEventsWithVietnameseCopyDeeplinksAndEventDeduplication() throws Exception {
        String recipient = "lifecycle-" + UUID.randomUUID();
        String deviceId = UUID.randomUUID().toString();
        String requestId = UUID.randomUUID().toString();

        String[] events = {
                event("evt-warranty", "WarrantyActivated", """
                        "ownerProfileId":"%s","deviceId":"%s"
                        """.formatted(recipient, deviceId)),
                event("evt-installation", "InstallationCompleted", """
                        "requesterProfileId":"%s","deviceId":"%s"
                        """.formatted(recipient, deviceId)),
                event("evt-reminder", "maintenance.reminder.due.v1", """
                        "ownerProfileId":"%s","deviceId":"%s","title":"Máy lạnh"
                        """.formatted(recipient, deviceId)),
                event("evt-booking", "booking.completed.v1", """
                        "requesterProfileId":"%s","bookingId":"%s","serviceName":"Bảo dưỡng"
                        """.formatted(recipient, requestId)),
                event("evt-care", "CareRecordUpdated", """
                        "ownerProfileId":"%s","deviceId":"%s"
                        """.formatted(recipient, deviceId)),
                event("evt-quote", "QuotationSent", """
                        "requesterProfileId":"%s","requestId":"%s"
                        """.formatted(recipient, requestId)),
                event("evt-rejected", "WarrantyRequestRejected", """
                        "requesterProfileId":"%s","requestId":"%s"
                        """.formatted(recipient, requestId)),
                event("evt-fallback", "FallbackToMarketplaceAvailable", """
                        "requesterProfileId":"%s","requestId":"%s"
                        """.formatted(recipient, requestId))
        };

        for (String event : events) {
            consumer.onDomainEvent(event);
        }
        consumer.onDomainEvent(events[0]);

        var page = inboxService.inboxPage(recipient, 1, 20);
        assertThat(page.items()).hasSize(8);
        assertThat(page.items()).allSatisfy(notification ->
                assertThat(notification.title()).isNotBlank());
        assertThat(page.items()).anySatisfy(notification ->
                assertThat(notification.title()).contains("Bảo hành"));
        assertThat(page.items()).anySatisfy(notification ->
                assertThat(notification.body()).contains("homecare://devices/" + deviceId));
        assertThat(page.items()).anySatisfy(notification ->
                assertThat(notification.body()).contains("homecare://requests/" + requestId));

        NotificationResponse first = page.items().getFirst();
        assertThat(objectMapper.writeValueAsString(first)).contains("deeplink");
    }

    @Test
    void ignoresUnknownLifecycleEventWithoutCreatingNotification() {
        String recipient = "unknown-" + UUID.randomUUID();
        consumer.onDomainEvent(event("evt-unknown", "UnknownLifecycleEvent", """
                "requesterProfileId":"%s"
                """.formatted(recipient)));

        assertThat(inboxService.inboxPage(recipient, 1, 20).items()).isEmpty();
    }

    @Test
    void handlesBookingAcceptedAndRethrowsCompletionCallbackPublishFailure() {
        String recipient = "accepted-" + UUID.randomUUID();
        String bookingId = UUID.randomUUID().toString();
        consumer.onDomainEvent(event("evt-accepted", DomainEventContracts.BOOKING_ACCEPTED, """
                "requesterProfileId":"%s","bookingId":"%s","serviceName":"Sửa điều hòa"
                """.formatted(recipient, bookingId)));
        assertThat(inboxService.inboxPage(recipient, 1, 20).items()).hasSize(1);

        RabbitTemplate failingRabbit = mock(RabbitTemplate.class);
        doThrow(new RuntimeException("broker down"))
                .when(failingRabbit).convertAndSend(anyString(), anyString(), anyString());
        @SuppressWarnings("unchecked")
        ObjectProvider<RabbitTemplate> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(failingRabbit);
        DomainEventConsumer isolated = new DomainEventConsumer(inboxService, objectMapper, provider);

        String pendingPayload = event("evt-pending-fail", DomainEventContracts.BOOKING_COMPLETION_PENDING_ACCEPTANCE, """
                "requesterProfileId":"%s","bookingId":"%s","serviceName":"Sửa điều hòa"
                """.formatted(recipient, bookingId));
        assertThatThrownBy(() -> isolated.onDomainEvent(pendingPayload))
                .isInstanceOf(IllegalStateException.class)
                .hasStackTraceContaining("completion delivery callback")
                .hasRootCauseMessage("broker down");
    }

    @Test
    void handlesQuotationAcceptedMatchedAndBidirectionalRescheduleLifecycleEvents() {
        String customer = "resched-cust-" + UUID.randomUUID();
        String tech = "resched-tech-" + UUID.randomUUID();
        String orgMember = "resched-org-" + UUID.randomUUID();
        String providerId = UUID.randomUUID().toString();
        String reqId = UUID.randomUUID().toString();
        String bookingId = UUID.randomUUID().toString();

        consumer.onDomainEvent(event("evt-sr-matched", DomainEventContracts.SERVICE_REQUEST_PROVIDER_MATCHED, """
                "requesterProfileId":"%s","serviceRequestId":"%s"
                """.formatted(customer, reqId)));
        consumer.onDomainEvent(event("evt-q-accepted", DomainEventContracts.QUOTATION_ACCEPTED, """
                "requesterProfileId":"%s","serviceRequestId":"%s"
                """.formatted(customer, reqId)));

        // Customer proposes reschedule -> org notified, customer NOT notified
        consumer.onDomainEvent(event("evt-resched-cust-req", DomainEventContracts.BOOKING_RESCHEDULE_REQUESTED, """
                "requesterProfileId":"%s","providerId":"%s","providerRecipientProfileIds":["%s"],"bookingId":"%s","pendingRescheduleBy":"CUSTOMER"
                """.formatted(customer, providerId, orgMember, bookingId)));
        // Provider proposes reschedule -> customer notified, org NOT notified
        consumer.onDomainEvent(event("evt-resched-prov-req", DomainEventContracts.BOOKING_RESCHEDULE_REQUESTED, """
                "requesterProfileId":"%s","providerId":"%s","providerRecipientProfileIds":["%s"],"bookingId":"%s","pendingRescheduleBy":"PROVIDER"
                """.formatted(customer, providerId, orgMember, bookingId)));
        // Provider confirms reschedule -> customer + technician notified, org NOT notified
        consumer.onDomainEvent(event("evt-resched-prov-conf", DomainEventContracts.BOOKING_RESCHEDULE_CONFIRMED, """
                "requesterProfileId":"%s","providerId":"%s","providerRecipientProfileIds":["%s"],"technicianProfileId":"%s","bookingId":"%s","rescheduleResponder":"PROVIDER"
                """.formatted(customer, providerId, orgMember, tech, bookingId)));
        // Customer confirms reschedule (with org fallback "org:<providerId>") -> org fallback + technician notified, customer NOT notified
        consumer.onDomainEvent(event("evt-resched-cust-conf", DomainEventContracts.BOOKING_RESCHEDULE_CONFIRMED, """
                "requesterProfileId":"%s","providerId":"%s","technicianProfileId":"%s","bookingId":"%s","rescheduleResponder":"CUSTOMER"
                """.formatted(customer, providerId, tech, bookingId)));
        // Provider declines reschedule -> customer notified, org NOT notified
        consumer.onDomainEvent(event("evt-resched-prov-decl", DomainEventContracts.BOOKING_RESCHEDULE_DECLINED, """
                "requesterProfileId":"%s","providerId":"%s","providerRecipientProfileIds":["%s"],"bookingId":"%s","rescheduleResponder":"PROVIDER"
                """.formatted(customer, providerId, orgMember, bookingId)));
        // Customer declines reschedule -> org notified, customer NOT notified
        consumer.onDomainEvent(event("evt-resched-cust-decl", DomainEventContracts.BOOKING_RESCHEDULE_DECLINED, """
                "requesterProfileId":"%s","providerId":"%s","providerRecipientProfileIds":["%s"],"bookingId":"%s","rescheduleResponder":"CUSTOMER"
                """.formatted(customer, providerId, orgMember, bookingId)));

        var custInbox = inboxService.inboxPage(customer, 1, 20).items();
        assertThat(custInbox).hasSize(5);
        assertThat(custInbox).anySatisfy(n -> assertThat(n.title()).contains("tiếp nhận"));
        assertThat(custInbox).anySatisfy(n -> assertThat(n.title()).contains("xác nhận"));
        assertThat(custInbox).anySatisfy(n -> assertThat(n.title()).contains("được đổi giờ"));
        assertThat(custInbox).anySatisfy(n -> assertThat(n.body()).contains("từ chối"));

        var orgInbox = inboxService.inboxPage(orgMember, 1, 20).items();
        assertThat(orgInbox).hasSize(2);
        assertThat(orgInbox).anySatisfy(n -> assertThat(n.title()).contains("đề xuất đổi lịch"));
        assertThat(orgInbox).anySatisfy(n -> assertThat(n.title()).contains("từ chối"));

        var orgFallbackInbox = inboxService.inboxPage("org:" + providerId, 1, 20).items();
        assertThat(orgFallbackInbox).hasSize(1);
        assertThat(orgFallbackInbox.getFirst().title()).contains("xác nhận đổi lịch");

        var techInbox = inboxService.inboxPage(tech, 1, 20).items();
        assertThat(techInbox).hasSize(2);
        assertThat(techInbox).allSatisfy(n -> assertThat(n.title()).contains("thay đổi thời gian"));
    }

    @Test
    void handlesCredentialRenewalReminderExpiredAndOfferingDeactivatedEventsIdempotently() {
        String manager1 = "cred-mgr1-" + UUID.randomUUID();
        String manager2 = "cred-mgr2-" + UUID.randomUUID();
        String credId = UUID.randomUUID().toString();
        String offeringId = UUID.randomUUID().toString();

        String reminderEvt = event("evt-cred-rem", DomainEventContracts.CREDENTIAL_RENEWAL_REMINDER, """
                "credentialId":"%s","credentialTypeName":"Chứng chỉ an toàn điện","expiresAt":"2027-01-15T23:59:59Z","recipientProfileIds":["%s","%s"]
                """.formatted(credId, manager1, manager2));
        String expiredEvt = event("evt-cred-exp", DomainEventContracts.CREDENTIAL_EXPIRED, """
                "credentialId":"%s","credentialTypeName":"Chứng chỉ an toàn điện","recipientProfileIds":["%s"]
                """.formatted(credId, manager1));
        String offeringDeactEvt = event("evt-off-deact", DomainEventContracts.OFFERING_DEACTIVATED, """
                "serviceOfferingId":"%s","serviceName":"Sửa điện tại nhà","reason":"CREDENTIAL_EXPIRED","recipientProfileIds":["%s"]
                """.formatted(offeringId, manager1));

        consumer.onDomainEvent(reminderEvt);
        consumer.onDomainEvent(reminderEvt); // idempotent duplicate
        consumer.onDomainEvent(expiredEvt);
        consumer.onDomainEvent(offeringDeactEvt);

        var mgr1Inbox = inboxService.inboxPage(manager1, 1, 20).items();
        assertThat(mgr1Inbox).hasSize(3);
        assertThat(mgr1Inbox).anySatisfy(n -> {
            assertThat(n.eventType()).isEqualTo(DomainEventContracts.CREDENTIAL_RENEWAL_REMINDER);
            assertThat(n.title()).contains("sắp hết hạn");
            assertThat(n.deeplink()).isEqualTo("/org/services?tab=qualifications#qualifications");
        });
        assertThat(mgr1Inbox).anySatisfy(n -> {
            assertThat(n.eventType()).isEqualTo(DomainEventContracts.CREDENTIAL_EXPIRED);
            assertThat(n.title()).contains("đã hết hạn");
        });
        assertThat(mgr1Inbox).anySatisfy(n -> {
            assertThat(n.eventType()).isEqualTo(DomainEventContracts.OFFERING_DEACTIVATED);
            assertThat(n.deeplink()).isEqualTo("/org/services");
        });

        var mgr2Inbox = inboxService.inboxPage(manager2, 1, 20).items();
        assertThat(mgr2Inbox).hasSize(1);

        // Technician-scoped credential events notify both technician & org manager with tech workforce deeplink
        String techProfile = "cred-tech-" + UUID.randomUUID();
        String mgrTech = "cred-mgrtech-" + UUID.randomUUID();
        String techId = UUID.randomUUID().toString();
        consumer.onDomainEvent(event("evt-tech-cred-rem", DomainEventContracts.CREDENTIAL_RENEWAL_REMINDER, """
                "ownerType":"TECHNICIAN","technicianId":"%s","technicianName":"Nguyễn Văn Đạt","credentialId":"%s","credentialTypeName":"Thẻ an toàn điện","expiresAt":"2027-01-15T23:59:59Z","recipientProfileIds":["%s","%s"]
                """.formatted(techId, credId, techProfile, mgrTech)));

        var techCredInbox = inboxService.inboxPage(techProfile, 1, 20).items();
        assertThat(techCredInbox).hasSize(1);
        assertThat(techCredInbox.getFirst().body()).contains("Nguyễn Văn Đạt");
        assertThat(techCredInbox.getFirst().deeplink()).isEqualTo("/org/workforce?techId=" + techId);
        assertThat(inboxService.inboxPage(mgrTech, 1, 20).items()).hasSize(1);
    }

    @Test
    void maintenanceReminderIncludesDeviceNameActivityDueDateAndNavigationTarget() throws Exception {
        String recipient = "maint-notif-" + UUID.randomUUID();
        String deviceId = UUID.randomUUID().toString();
        String scheduleId = UUID.randomUUID().toString();

        consumer.onDomainEvent(event("evt-maint-due-" + UUID.randomUUID(), DomainEventContracts.MAINTENANCE_REMINDER_DUE, """
                "ownerProfileId":"%s","deviceId":"%s","deviceName":"Máy lạnh Daikin phòng ngủ","scheduleId":"%s","title":"Vệ sinh lưới lọc","dueOn":"2026-12-20"
                """.formatted(recipient, deviceId, scheduleId)));

        var inbox = inboxService.inboxPage(recipient, 1, 20).items();
        assertThat(inbox).hasSize(1);
        NotificationResponse reminder = inbox.getFirst();
        assertThat(reminder.body())
                .contains("Máy lạnh Daikin phòng ngủ")
                .contains("Vệ sinh lưới lọc")
                .contains("2026-12-20");
        assertThat(reminder.deeplink()).isEqualTo("homecare://devices/" + deviceId);
    }

    private String event(String id, String type, String data) {
        return """
                {"eventId":"%s","eventType":"%s","data":{%s}}
                """.formatted(id, type, data);
    }
}
