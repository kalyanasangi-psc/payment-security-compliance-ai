#!/usr/bin/perl
# Map requirement IDs between two inventory versions by matching
# (part, section, subsection, lead_in, text) in document order.
# Usage: perl map_ids.pl OLD.csv NEW.csv > ID_MAP.csv
# Output columns: old_id,new_id,status  (status: same | renumbered | removed | added)
use strict; use warnings; use utf8;
binmode STDOUT, ':encoding(UTF-8)';
sub parse { my $l=shift; my @f; while ($l =~ /\G(?:"((?:[^"]|"")*)"|([^,]*))(?:,|$)/g) { my $v = defined $1 ? $1 : $2; $v =~ s/""/"/g; push @f,$v; last if pos($l) >= length($l); } return @f; }
sub load { my $fn=shift; open my $fh,'<:encoding(UTF-8)',$fn or die "$fn: $!"; <$fh>; my @r;
  while (my $l=<$fh>) { chomp $l; my @f=parse($l); push @r, { id=>$f[0], key=>join("\x1f",@f[1,3,5,7,8]) }; } return @r; }
my @old=load($ARGV[0]); my @new=load($ARGV[1]);
my %q; push @{$q{$_->{key}}}, $_->{id} for @new;
my %used;
print "old_id,new_id,status\n";
for my $o (@old) {
  my $n = shift @{$q{$o->{key}} || []};
  if (defined $n) { $used{$n}=1; print "$o->{id},$n,", ($n eq $o->{id} ? 'same' : 'renumbered'), "\n"; }
  else { print "$o->{id},,removed\n"; }
}
for my $n (@new) { print ",$n->{id},added\n" unless $used{$n->{id}}; }
