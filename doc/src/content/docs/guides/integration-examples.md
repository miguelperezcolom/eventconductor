---
title: Integration Examples
description: Complete integrations built from the pieces of the integration layer — a polling trigger, TRANSFORM, connector calls and a person in the loop — each a definition you can copy, validated by the build.
---

Each example is a whole definition, end to end: something new appears in a system that cannot push (a **polling trigger**), the data is reshaped (**`TRANSFORM`**), APIs are called through **connectors** with **stored credentials**, and a **person decides** where a decision matters. Every example on this page is schema-checked and validated against the [connector pack](/guides/connector-pack/) by the build.

None of them cancels a guest's booking on its own: a process notifies, offers alternatives and acts on what a person — the guest, or staff speaking with the guest — decided.

To run one you need `integration-credentials`, `integration-connectors`, `connectors` and `integration-polling` beside the engine ([Integrations](/guides/integrations/)), the credentials it names, and the forms its `USER_TASK`s use. Try any step from the IDE before importing it ([Trying a Step](/guides/trying-a-step/)), and a poll with `POST /workflow/api/try/poll`.

## Partner bookings from a shared sheet

A tour operator adds its bookings to a Google Sheet; the hotel has no API from them. Every five minutes the sheet is read, each new row starts one process: the booking is announced to the front desk on Slack, a guest with special requests gets a person who confirms them, and the guest receives a confirmation e-mail. The row is never processed twice.

Credentials: `partner-sheet` and `hotel-mailbox` are `oauth2-authorization-code` credentials of a Google app (scopes `spreadsheets.readonly` and `gmail.send`); `slack-frontdesk` is a Slack bot token (`bearer`).

```yaml
id: partner-sheet-bookings
name: Look after the bookings a tour operator adds to its sheet
version: 1
triggers:
  - id: partner-rows
    poll:
      every: PT5M
      http:
        operation: google-sheets/values.get
        auth: { credential: partner-sheet }
        input:
          spreadsheetId: 1AbCdTourOperatorBookings
          range: "Bookings!A2:G"
      items: body.values
      itemId: "${item[0]}"                     # column A: the operator's booking reference
      initial: skip                            # rows already there when the trigger starts are not new
    businessKey: "partner-booking-${data[0]}"
    variables:
      bookingId: "${data[0]}"
      guestName: "${data[1]}"
      guestEmail: "${data[2]}"
      arrival: "${data[3]}"
      nights: "${data[4]}"
      roomType: "${data[5]}"
      requests: "${count(data) > 6 ? data[6] : ''}"   # Sheets leaves trailing empty cells out
steps:
  - id: start
    type: START
    name: New row in the sheet
  - id: shape
    type: TRANSFORM
    name: Prepare the booking
    preconditionStepId: start
    set:
      firstName: "${split(trim(guestName), ' ')[0]}"
      arrivalText: "${formatDate(arrival, 'EEEE d MMMM')}"
      departure: "${addDuration(arrival, 'P' + nights + 'D')}"
  - id: announce
    type: HTTP_CALL
    name: Tell the front desk
    preconditionStepId: shape
    http:
      operation: slack/chat.postMessage
      auth: { credential: slack-frontdesk }
      input:
        channel: "#front-desk"
        text: "Tour-operator booking ${bookingId}: ${guestName}, ${roomType}, arriving ${arrivalText} for ${nights} nights"
      output:
        announcementTs: ts
  - id: has-requests
    type: CHOICE
    name: Special requests?
    preconditionStepId: announce
  - id: confirm-requests
    type: USER_TASK
    name: Confirm the special requests
    formId: special-requests
    preconditions:
      - stepId: has-requests
        expression: "requests != null && requests != ''"
    assignment:
      candidateGroups: [front-desk]
      dueDate: P1D
  - id: requests-done
    type: JOIN
    name: Requests handled
    joinType: XOR
    preconditionStepIds: [has-requests, confirm-requests]
  - id: confirm
    type: HTTP_CALL
    name: Send the guest a confirmation
    preconditionStepId: requests-done
    http:
      operation: gmail/messages.send
      auth: { credential: hotel-mailbox }
      input:
        to: "${guestEmail}"
        subject: "Your stay from ${arrivalText}"
        text: "Dear ${firstName}, we look forward to welcoming you on ${arrivalText} until ${formatDate(departure, 'EEEE d MMMM')}. Booking ${bookingId}."
  - id: end
    type: END
    name: Booking looked after
    preconditionStepId: confirm
```

What to notice: the Sheets row is an array, so `data[0]` is column A; `initial: skip` means switching the trigger on does not mail every guest already in the sheet; `gmail/messages.send` is not retried blindly (an e-mail that may have gone becomes an incident a person retries), while the Slack post is retried on rate limits.

## Overbooking escalations from Jira

Revenue management opens a Jira issue labelled `overbooking` when a night is oversold. Each new issue starts a process: the duty managers are alerted on Teams, a manager calls the affected guest and agrees an option — an upgrade, a partner hotel at the hotel's cost, other dates — and the decision is written back on the issue. Nobody is cancelled by the process.

Credentials: `jira-revenue` is `basic` (a service account's e-mail and an API token, bound to `acme-hotels.atlassian.net`); `teams-duty` is an `oauth2-authorization-code` credential of a Microsoft Entra app, consented by the duty-manager service account (`ChannelMessage.Send`).

```yaml
id: overbooking-escalation
name: Resolve an overbooked night with the guest
version: 1
triggers:
  - id: overbooking-issues
    poll:
      every: PT2M
      http:
        operation: jira/issues.search
        auth: { credential: jira-revenue }
        input:
          site: acme-hotels
          jql: "project = REV AND labels = overbooking AND statusCategory = 'To Do' ORDER BY created ASC"
          fields: "summary,customfield_10050,customfield_10051,customfield_10052"
      items: body.issues
      itemId: "${item.key}"
    businessKey: "overbooking-${data.key}"
    variables:
      issueKey: "${data.key}"
      summary: "${data.fields.summary}"
      bookingId: "${data.fields.customfield_10050}"
      guestName: "${data.fields.customfield_10051}"
      night: "${data.fields.customfield_10052}"
steps:
  - id: start
    type: START
    name: Night oversold
  - id: shape
    type: TRANSFORM
    name: Prepare the alert
    preconditionStepId: start
    set:
      nightText: "${formatDate(night, 'EEE d MMM')}"
      alert: "<b>Overbooking</b> on ${formatDate(night, 'EEE d MMM')}: booking ${bookingId} (${guestName}) has no room. Jira ${issueKey}."
  - id: alert
    type: HTTP_CALL
    name: Alert the duty managers
    preconditionStepId: shape
    http:
      operation: microsoft-teams/channels.postMessage
      auth: { credential: teams-duty }
      input:
        teamId: 3f9c2a5e-duty-managers
        channelId: "19:dutymanagers@thread.tacv2"
        subject: "Overbooking ${nightText}"
        content: "${alert}"
        contentType: html
        importance: urgent
      output:
        alertMessageId: messageId
  - id: agree
    type: USER_TASK
    name: Call the guest and agree an option
    formId: overbooking-option
    preconditionStepId: alert
    assignment:
      candidateGroups: [duty-managers]
      priority: 90
      dueDate: PT2H
  - id: record
    type: HTTP_CALL
    name: Record the agreement on the issue
    preconditionStepId: agree
    http:
      operation: jira/issues.comment
      auth: { credential: jira-revenue }
      input:
        site: acme-hotels
        issueKey: "${issueKey}"
        text: "${handledBy} agreed with ${guestName}: ${agreedOption}. ${notes}"
  - id: reply
    type: HTTP_CALL
    name: Close the loop in Teams
    preconditionStepId: record
    http:
      operation: microsoft-teams/channels.replyToMessage
      auth: { credential: teams-duty }
      input:
        teamId: 3f9c2a5e-duty-managers
        channelId: "19:dutymanagers@thread.tacv2"
        messageId: "${alertMessageId}"
        content: "Resolved by ${handledBy}: ${agreedOption}."
  - id: end
    type: END
    name: Guest looked after
    preconditionStepId: reply
```

The `USER_TASK`'s form writes `agreedOption`, `notes` and `handledBy`. A poll that keeps failing (Jira down, the credential revoked) shows the trigger as *Failing* on the Events page and raises an incident; the issues it missed are picked up on the next successful poll, because they are still `To Do`.

## Failed deposits from the PMS

The property-management system has a REST API but no webhooks. It lists the bookings whose card was declined when the deposit was taken. For each one, reservations ask the guest — never the process — what to do: a new card is held through Stripe, or the booking is kept without a deposit, or, if the guest asks for it, staff cancel it in the PMS themselves.

This poll calls the PMS directly (no connector): any `HTTP_CALL` `http` block works in a poll. Credentials: `pms-api` is an `api-key`, bound to `pms.acme-hotels.example`; `stripe-hotel` a Stripe restricted key (`bearer`); `slack-reservations` a bot token.

```yaml
id: failed-deposit-follow-up
name: Follow up a deposit the guest's card declined
version: 1
triggers:
  - id: declined-deposits
    poll:
      every: PT10M
      http:
        method: GET
        url: https://pms.acme-hotels.example/api/v2/deposits
        query:
          status: declined
          updatedSince: "${cursor}"
        auth: { credential: pms-api }
      items: body.deposits
      itemId: "${item.depositId}"
      cursor: "${max(map(items, d -> d.updatedAt))}"
    businessKey: "deposit-${data.bookingId}"
    variables:
      bookingId: "${data.bookingId}"
      guestName: "${data.guest.name}"
      guestEmail: "${data.guest.email}"
      amount: "${data.amount}"
      amountCents: "${data.amountMinor}"          # Stripe takes the smallest currency unit
      currency: "${data.currency}"
      stripeCustomerId: "${data.stripeCustomerId}"
      arrival: "${data.arrival}"
steps:
  - id: start
    type: START
    name: Deposit declined
  - id: shape
    type: TRANSFORM
    name: Prepare the follow-up
    preconditionStepId: start
    set:
      amountText: "${amount} ${upper(currency)}"
      arrivalText: "${formatDate(arrival, 'd MMM')}"
  - id: notify
    type: HTTP_CALL
    name: Tell reservations
    preconditionStepId: shape
    http:
      operation: slack/chat.postMessage
      auth: { credential: slack-reservations }
      input:
        channel: "#reservations"
        text: "Deposit of ${amountText} declined for booking ${bookingId} (${guestName}, arriving ${arrivalText}). A task is waiting."
  - id: ask-guest
    type: USER_TASK
    name: Ask the guest how to secure the booking
    formId: deposit-follow-up
    preconditionStepId: notify
    assignment:
      candidateGroups: [reservations]
      dueDate: P1D
  - id: decision
    type: CHOICE
    name: What did the guest decide?
    preconditionStepId: ask-guest
  - id: hold
    type: HTTP_CALL
    name: Hold the deposit on the new card
    preconditions:
      - stepId: decision
        expression: "guestDecision == 'new-card'"
    http:
      operation: stripe/paymentIntents.create
      auth: { credential: stripe-hotel }
      input:
        amount: "${amountCents}"
        currency: "${lower(currency)}"
        customer: "${stripeCustomerId}"
        paymentMethod: "${newPaymentMethodId}"
        captureMethod: manual
        description: "Deposit for booking ${bookingId}"
        metadata: { bookingId: "${bookingId}" }
      output:
        depositIntentId: paymentIntentId
  - id: note
    type: HTTP_CALL
    name: Note the guest's decision in the PMS
    preconditions:
      - stepId: decision
        expression: "guestDecision != 'new-card'"
    http:
      method: POST
      url: "https://pms.acme-hotels.example/api/v2/bookings/${bookingId}/notes"
      auth: { credential: pms-api }
      body:
        text: "Deposit declined. Guest decided: ${guestDecision}. Handled by ${handledBy}."
  - id: done
    type: JOIN
    name: Decision applied
    joinType: XOR
    preconditionStepIds: [hold, note]
  - id: end
    type: END
    name: Deposit followed up
    preconditionStepId: done
```

The form writes `guestDecision` (`new-card`, `keep-without-deposit`, `guest-asked-to-cancel`), `newPaymentMethodId` when there is one, and `handledBy`. When a guest asks to cancel, the process only records it: staff cancel in the PMS, where the cancellation policy and the refund are theirs to apply. A declined new card (`card_declined`, a named error of the Stripe connector) is an incident on this one process — reservations call the guest again and retry the step.

## More

- The [connector pack's examples](/guides/connector-pack/#example-definitions) — one per connector, in `modules/connectors/examples`.
- [Polling Triggers](/guides/polling-triggers/), [Connectors](/guides/connectors/), [Stored Credentials](/guides/credentials/), [Transforming Data](/guides/transforming-data/).
