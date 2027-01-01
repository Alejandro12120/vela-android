use std::sync::Arc;
use std::time::{Duration, Instant};

use alacritty_terminal::event::WindowSize;
use russh::{Channel, ChannelMsg, ChannelReadHalf, ChannelWriteHalf, client};
use tokio::sync::{mpsc, oneshot, watch};

use super::{Shared, TerminalError};

type Writer = ChannelWriteHalf<client::Msg>;

pub(super) enum Command {
    Input(Vec<u8>),
    Resize(WindowSize),
}

pub(super) struct Request {
    pub command: Command,
    pub answer: oneshot::Sender<Result<(), TerminalError>>,
}

fn pixels(size: WindowSize) -> (u32, u32) {
    (
        u32::from(size.num_cols) * u32::from(size.cell_width),
        u32::from(size.num_lines) * u32::from(size.cell_height),
    )
}

async fn accepted(
    reader: &mut ChannelReadHalf,
    writer: &Writer,
    shared: &Shared,
) -> Result<(), TerminalError> {
    loop {
        match reader.wait().await {
            Some(ChannelMsg::Success) => return Ok(()),
            Some(ChannelMsg::WindowAdjusted { .. }) => {}
            Some(ChannelMsg::Data { data } | ChannelMsg::ExtendedData { data, .. }) => {
                let replies = shared.change(|model| model.feed(&data));
                for reply in replies {
                    writer.data_bytes(reply).await?;
                }
            }
            _ => return Err(TerminalError::Channel),
        }
    }
}

async fn setup(
    reader: &mut ChannelReadHalf,
    writer: &Writer,
    shared: &Shared,
    size: WindowSize,
    term: &str,
    start_command: Option<&str>,
) -> Result<(), TerminalError> {
    let (width, height) = pixels(size);
    writer
        .request_pty(
            true,
            term,
            u32::from(size.num_cols),
            u32::from(size.num_lines),
            width,
            height,
            &[],
        )
        .await?;
    accepted(reader, writer, shared).await?;
    if let Some(command) = start_command {
        writer.exec(true, command).await?;
    } else {
        writer.request_shell(true).await?;
    }
    accepted(reader, writer, shared).await
}

#[allow(clippy::too_many_arguments)]
pub(super) async fn run(
    channel: Channel<client::Msg>,
    shared: Arc<Shared>,
    mut commands: mpsc::Receiver<Request>,
    mut shutdown: watch::Receiver<bool>,
    ready: oneshot::Sender<Result<(), TerminalError>>,
    size: WindowSize,
    term: String,
    start_command: Option<String>,
) {
    let (mut reader, writer) = channel.split();
    let opened = tokio::select! {
        _ = shutdown.changed() => Err(TerminalError::Closed),
        result = tokio::time::timeout(
            Duration::from_secs(20),
            setup(&mut reader, &writer, &shared, size, &term, start_command.as_deref()),
        ) => result.unwrap_or(Err(TerminalError::Timeout)),
    };
    let success = opened.is_ok();
    let _ = ready.send(opened);
    if success {
        // Keep reads running while input waits for SSH flow-control credit. A bounded reply
        // queue applies backpressure to a remote flooding device-status/color queries.
        let (replies, mut reply_rx) = mpsc::channel(32);
        tokio::select! {
            _ = shutdown.changed() => {}
            _ = read(&mut reader, &shared, replies) => {}
            _ = write(&writer, &shared, &mut commands, &mut reply_rx) => {}
        }
    }
    // Include any buffered synchronized output in the last frame, even on remote EOF/close.
    shared.change(|model| {
        let _ = model.flush_sync();
    });
    // Cancellation drops pending data futures, so blocked window credit cannot delay closure.
    let _ = tokio::time::timeout(Duration::from_secs(5), async {
        let _ = writer.eof().await;
        let _ = writer.close().await;
    })
    .await;
    commands.close();
    shared.finish();
}

async fn sync_timeout(deadline: Option<Instant>) {
    if let Some(deadline) = deadline {
        tokio::time::sleep_until(tokio::time::Instant::from_std(deadline)).await;
    } else {
        std::future::pending::<()>().await;
    }
}

async fn read(reader: &mut ChannelReadHalf, shared: &Shared, replies: mpsc::Sender<Vec<u8>>) {
    loop {
        let deadline = shared
            .model
            .lock()
            .unwrap_or_else(|error| error.into_inner())
            .sync_deadline();
        let output = tokio::select! {
            message = reader.wait() => match message {
                Some(ChannelMsg::Data { data } | ChannelMsg::ExtendedData { data, .. }) => {
                    shared.change(|model| model.feed(&data))
                }
                Some(ChannelMsg::ExitStatus { exit_status }) => {
                    shared.change(|model| model.exit_status = Some(exit_status));
                    continue;
                }
                // EOF is not channel close: OpenSSH can send exit-status after EOF.
                Some(ChannelMsg::Eof) => continue,
                Some(ChannelMsg::Close) | None => return,
                _ => continue,
            },
            _ = sync_timeout(deadline) => shared.change(|model| model.flush_sync()),
        };
        for reply in output {
            if replies.send(reply).await.is_err() {
                return;
            }
        }
    }
}

async fn write(
    writer: &Writer,
    shared: &Shared,
    commands: &mut mpsc::Receiver<Request>,
    replies: &mut mpsc::Receiver<Vec<u8>>,
) {
    loop {
        tokio::select! {
            request = commands.recv() => {
                let Some(request) = request else { return };
                let result = match request.command {
                    Command::Input(bytes) => writer.data_bytes(bytes).await,
                    Command::Resize(size) => {
                        shared.change(|model| model.resize(size));
                        let (width, height) = pixels(size);
                        writer.window_change(
                            u32::from(size.num_cols),
                            u32::from(size.num_lines),
                            width,
                            height,
                        ).await
                    }
                };
                let failed = result.is_err();
                let _ = request.answer.send(result.map_err(TerminalError::from));
                if failed {
                    return;
                }
            }
            reply = replies.recv() => {
                let Some(reply) = reply else { return };
                if writer.data_bytes(reply).await.is_err() {
                    return;
                }
            }
        }
    }
}
