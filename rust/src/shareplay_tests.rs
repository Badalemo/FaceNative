use rustpush::facetime::facenative_shareplay::*;
use rustpush::facetime::facetimep::Handle;

#[test]
fn activity_names_screen_sharing_and_its_sharer() {
    let handle = Handle { value: "peer@example.com".to_owned(), ..Default::default() };
    let session = screen_share_activity(handle, 978307205.0).unwrap();
    let activity = session.activity.unwrap();
    assert_eq!(activity.activity_identifier, "com.apple.FaceTime.ScreenSharing");
    assert_eq!(activity.timestamp_as_time_interval_since_reference_date, Some(5.0));
    assert_ne!(activity.identifier_uuid_string, session.identifier_uuid_string);
    let context: plist::Value = plist::from_bytes(&activity.application_context).unwrap();
    let context = context.as_dictionary().unwrap();
    assert_eq!(context["sharerHandleValue"].as_string(), Some("peer@example.com"));
    let remote = context["currentRemoteAttributes"].as_dictionary().unwrap();
    assert!(remote.contains_key("systemRootLayerTransform"));
}

#[test]
fn plugin_request_uses_the_expected_wire_fields() {
    // Field 10 holding operation 1 and the name.
    assert_eq!(plugin_request(1), b"\x52\x0a\x08\x01\x12\x06PubSub");
}

#[test]
fn message_log_hides_links_and_keeps_activities_and_unknown_fields() {
    // Type 8, link (11), activity (9), and field 125, which we have no name for.
    let text = describe_message(b"\x10\x08\x5a\x06secret\x4a\x03ABC\xea\x07\x02hi");
    assert_eq!(text, "2=8 11=[6 bytes hidden] 9=[3]414243 125=[2]6869");
}

#[test]
fn reply_log_shows_only_the_plugin_answer() {
    // Participant id 7 in field 11, then a stand-in for a token.
    let text = describe_reply(b"\x5a\x02\x08\x07\x4a\x03abc");
    assert_eq!(text, "11=[2]0807 9=[3 bytes hidden]");
}

#[test]
fn broken_messages_do_not_panic() {
    assert!(describe_message(b"\x4a\xff\x01a").contains("unreadable"));
    assert!(describe_message(&[0xff; 12]).contains("unreadable"));
    assert_eq!(describe_message(b""), "");
}

#[test]
fn push_log_shows_sizes_only() {
    let mut fields = plist::Dictionary::new();
    fields.insert("k".to_owned(), plist::Value::Data(vec![0xab; 16]));
    fields.insert("c".to_owned(), plist::Value::Integer(7.into()));
    assert_eq!(describe_fields(&plist::Value::Dictionary(fields)), "c=7 k=data[16]");
}
