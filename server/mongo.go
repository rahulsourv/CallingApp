package main

// MongoDB persistence. The store keeps serving from memory; this loads everything at startup and then
// writes only what changed, once a second. Collections: users, convs, events, sessions, meta.

import (
	"context"
	"errors"
	"log"
	"sync"
	"time"

	"go.mongodb.org/mongo-driver/v2/bson"
	"go.mongodb.org/mongo-driver/v2/mongo"
	"go.mongodb.org/mongo-driver/v2/mongo/options"
)

type MongoStore struct {
	db      *mongo.Database
	mu      sync.Mutex
	pending *delta // what failed to save last time, retried on the next save
	failing bool
}

type sessionDoc struct {
	Hash string `bson:"_id"`
	User int64  `bson:"user"`
}

func OpenMongo(uri, dbName string) (*MongoStore, error) {
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()
	c, err := mongo.Connect(options.Client().ApplyURI(uri).SetAppName("callingapp").SetTimeout(15 * time.Second))
	if err != nil {
		return nil, err
	}
	if err := c.Ping(ctx, nil); err != nil {
		return nil, err
	}
	return &MongoStore{db: c.Database(dbName)}, nil
}

func loadAll[T any](ctx context.Context, col *mongo.Collection) ([]*T, error) {
	cur, err := col.Find(ctx, bson.D{}, options.Find().SetSort(bson.D{{Key: "_id", Value: 1}}))
	if err != nil {
		return nil, err
	}
	var out []*T
	err = cur.All(ctx, &out)
	return out, err
}

func (m *MongoStore) Load() (*snapshot, error) {
	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Minute)
	defer cancel()
	snap := &snapshot{Hashes: map[string]int64{}}
	var err error
	if snap.Users, err = loadAll[User](ctx, m.db.Collection("users")); err != nil {
		return nil, err
	}
	if snap.Convs, err = loadAll[Conv](ctx, m.db.Collection("convs")); err != nil {
		return nil, err
	}
	if snap.Events, err = loadAll[Event](ctx, m.db.Collection("events")); err != nil {
		return nil, err
	}
	sessions, err := loadAll[sessionDoc](ctx, m.db.Collection("sessions"))
	if err != nil {
		return nil, err
	}
	for _, s := range sessions {
		snap.Hashes[s.Hash] = s.User
	}
	var meta struct {
		NextID int64 `bson:"nextId"`
	}
	err = m.db.Collection("meta").FindOne(ctx, bson.D{{Key: "_id", Value: "ids"}}).Decode(&meta)
	if err != nil && !errors.Is(err, mongo.ErrNoDocuments) {
		return nil, err
	}
	snap.NextID = meta.NextID
	// Never hand out an id that is already taken, even if the counter was not saved in time.
	for _, u := range snap.Users {
		snap.NextID = max(snap.NextID, u.ID+1)
	}
	for _, c := range snap.Convs {
		snap.NextID = max(snap.NextID, c.ID+1)
	}
	if n := len(snap.Events); n > 0 {
		snap.NextID = max(snap.NextID, snap.Events[n-1].ID+1)
	}
	return snap, nil
}

// Save writes d (merged with anything still pending). On failure it keeps the data for the next try.
func (m *MongoStore) Save(d *delta) {
	m.mu.Lock()
	defer m.mu.Unlock()
	if m.pending != nil {
		d = merge(m.pending, d)
		m.pending = nil
	}
	if d.empty() && !m.failing {
		return
	}
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()
	if err := m.write(ctx, d); err != nil {
		if !m.failing {
			log.Printf("MongoDB save failed, will retry: %v", err)
		}
		m.failing = true
		m.pending = d
		return
	}
	if m.failing {
		log.Printf("MongoDB save working again")
	}
	m.failing = false
}

func (m *MongoStore) write(ctx context.Context, d *delta) error {
	upsert := options.Replace().SetUpsert(true)
	// Events first: they are the bulk, and inserting them again after a partial failure is harmless.
	if len(d.Events) > 0 {
		docs := make([]any, len(d.Events))
		for i, e := range d.Events {
			docs[i] = e
		}
		_, err := m.db.Collection("events").InsertMany(ctx, docs, options.InsertMany().SetOrdered(false))
		if err != nil && !onlyDuplicates(err) {
			return err
		}
	}
	for i := range d.Users {
		u := &d.Users[i]
		if _, err := m.db.Collection("users").ReplaceOne(ctx, bson.D{{Key: "_id", Value: u.ID}}, u, upsert); err != nil {
			return err
		}
	}
	for i := range d.Convs {
		c := &d.Convs[i]
		if _, err := m.db.Collection("convs").ReplaceOne(ctx, bson.D{{Key: "_id", Value: c.ID}}, c, upsert); err != nil {
			return err
		}
	}
	for h, id := range d.Tokens {
		if _, err := m.db.Collection("sessions").ReplaceOne(ctx, bson.D{{Key: "_id", Value: h}}, sessionDoc{h, id}, upsert); err != nil {
			return err
		}
	}
	_, err := m.db.Collection("meta").ReplaceOne(ctx, bson.D{{Key: "_id", Value: "ids"}}, bson.D{{Key: "nextId", Value: d.NextID}}, upsert)
	return err
}

func onlyDuplicates(err error) bool {
	var bw mongo.BulkWriteException
	if !errors.As(err, &bw) || bw.WriteConcernError != nil {
		return false
	}
	for _, we := range bw.WriteErrors {
		if we.Code != 11000 {
			return false
		}
	}
	return true
}

// merge: b is newer than a.
func merge(a, b *delta) *delta {
	out := &delta{NextID: max(a.NextID, b.NextID), Tokens: map[string]int64{}}
	users := map[int64]User{}
	for _, u := range a.Users {
		users[u.ID] = u
	}
	for _, u := range b.Users {
		users[u.ID] = u
	}
	for _, u := range users {
		out.Users = append(out.Users, u)
	}
	convs := map[int64]Conv{}
	for _, c := range a.Convs {
		convs[c.ID] = c
	}
	for _, c := range b.Convs {
		convs[c.ID] = c
	}
	for _, c := range convs {
		out.Convs = append(out.Convs, c)
	}
	out.Events = append(append(out.Events, a.Events...), b.Events...)
	for h, id := range a.Tokens {
		out.Tokens[h] = id
	}
	for h, id := range b.Tokens {
		out.Tokens[h] = id
	}
	return out
}
