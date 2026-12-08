//! Vote data types: `ParsedVote` (internal, after verification) and
//! `VoteOut` (serialized to JSON for the Java callback).

use serde::Serialize;

#[derive(Debug, Clone, PartialEq)]
pub(crate) struct ParsedVote {
    pub(crate) service_name: String,
    pub(crate) username: String,
    pub(crate) address: String,
    pub(crate) time_stamp: String,
}

#[derive(Serialize)]
pub(crate) struct VoteOut {
    #[serde(rename = "serviceName")]
    pub(crate) service_name: String,
    pub(crate) username: String,
    pub(crate) address: String,
    #[serde(rename = "timeStamp")]
    pub(crate) time_stamp: String,
    #[serde(rename = "sourceAddress")]
    pub(crate) source_address: String,
    #[serde(rename = "processUs")]
    pub(crate) process_us: u64,
}
