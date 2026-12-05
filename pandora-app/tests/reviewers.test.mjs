import test from 'node:test';
import assert from 'node:assert/strict';
import {userById, canReviewRequest, visibleRequests} from '../src/domain.js';

const manager = userById('manager'), admin = userById('admin'), founder = userById('founder');
const lin = userById('lin'), chen = userById('chen');
const request = (overrides = {}) => ({id:'r1', proposer:'manager', status:'pending', reviewers:['admin','founder'], reviews:[], ...overrides});

test('every selected reviewer can vote once and self review is forbidden', () => {
  const pending = request();
  assert.equal(canReviewRequest(admin, pending), true);
  assert.equal(canReviewRequest(founder, pending), true);
  assert.equal(canReviewRequest(manager, pending), false);
  assert.equal(canReviewRequest(lin, pending), false);
  const voted = request({reviews:[{reviewer:'admin',approve:true}]});
  assert.equal(canReviewRequest(admin, voted), false);
  assert.equal(canReviewRequest(founder, voted), true);
});

test('disabled, completed and rejected requests cannot be reviewed', () => {
  assert.equal(canReviewRequest({...admin,enabled:false}, request()), false);
  assert.equal(canReviewRequest(admin, request({status:'approved'})), false);
  assert.equal(canReviewRequest(admin, request({status:'rejected'})), false);
});

test('legacy unassigned requests remain limited to global reviewers', () => {
  const legacy = request({reviewers:[]});
  assert.equal(canReviewRequest(admin, legacy), true);
  assert.equal(canReviewRequest(founder, legacy), true);
  assert.equal(canReviewRequest(lin, legacy), false);
});

test('request visibility includes proposer, selected reviewers and global roles only', () => {
  const assigned = request({reviewers:['lin','chen']});
  const unrelated = request({id:'r2',reviewers:['admin']});
  const db = {requests:[assigned,unrelated]};
  assert.deepEqual(visibleRequests(db,lin).map(r => r.id), ['r1']);
  assert.deepEqual(visibleRequests(db,chen).map(r => r.id), ['r1']);
  assert.deepEqual(visibleRequests(db,manager).map(r => r.id), ['r1','r2']);
  assert.deepEqual(visibleRequests(db,founder).map(r => r.id), ['r1','r2']);
  assert.deepEqual(visibleRequests(db,userById('zhou')), []);
});
