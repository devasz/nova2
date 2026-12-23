// Package bus is the in-process pub/sub fan-out for stream frames and device events.
package bus

// ponytail: in-memory Bus is the MVP; swap this impl for NATS JetStream when
// multi-node gateway is real (Bus interface is the seam).
type Bus interface {
	// Publish delivers a topic + payload to all current subscribers.
	Publish(topic string, msg any)
	// Subscribe returns an unbuffered delivery channel and a cancel func.
	// Messages published after Subscribe are delivered; Senders must not block
	// on slow subscribers (fast path per subscriber).
	Subscribe(topic string) (<-chan any, func())
}

type memBus struct {
	subLock chan struct{}
	subs    map[string]map[chan any]struct{}
}

// NewMem returns a Bus with per-subscriber drop-on-full delivery.
func NewMem() Bus {
	return &memBus{
		subLock: make(chan struct{}, 1),
		subs:    map[string]map[chan any]struct{}{},
	}
}

func (b *memBus) Publish(topic string, msg any) {
	b.subLock <- struct{}{}
	defer func() { <-b.subLock }()
	for ch := range b.subs[topic] {
		select {
		case ch <- msg:
		default: // slow subscriber: drop rather than block the agent
		}
	}
}

func (b *memBus) Subscribe(topic string) (<-chan any, func()) {
	ch := make(chan any, 16)
	b.subLock <- struct{}{}
	if b.subs[topic] == nil {
		b.subs[topic] = map[chan any]struct{}{}
	}
	b.subs[topic][ch] = struct{}{}
	<-b.subLock
	cancel := func() {
		b.subLock <- struct{}{}
		defer func() { <-b.subLock }()
		delete(b.subs[topic], ch)
	}
	return ch, cancel
}
