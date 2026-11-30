#!/usr/bin/perl
# Build a stable requirement inventory from the master requirements baseline.
# Read-only on the source. Output: CSV on stdout.
#
# ID scheme: P<part>-S<section>-<nnn>   e.g. P09-S49-007
#   - <nnn> is the 1-based ordinal of the requirement statement within its section.
#   - IDs are stable only for a frozen baseline version (current: V1.2; V1.1 IDs mapped via map_ids.pl). A new baseline version
#     must be re-inventoried and diffed; IDs are never silently renumbered in place.
#
# What counts as a requirement statement:
#   - bullet items ("- ...") and numbered items ("1. ...")
#   - table body rows (header and separator rows excluded)
#   - prose sentences/paragraph lines
# Excluded: headings, fenced code/mermaid blocks, horizontal rules, blank lines.
# Prose lines ending in ':' are treated as lead-ins and attached to the following items.
#
# Usage: perl build_inventory.pl MASTER_PRODUCT_REQUIREMENTS_V1.2.md > REQUIREMENT_INVENTORY.csv
use strict;
use warnings;
use utf8;

my $src = shift or die "usage: $0 <master.md>\n";
open(my $fh, '<:encoding(UTF-8)', $src) or die "cannot open $src: $!\n";
binmode(STDOUT, ':encoding(UTF-8)');

my ($part, $part_title, $sec, $sec_title, $sub) = (0, 'Preamble', 0, 'Product parameters', '');
my ($in_fence, $lead, $n, $table_hdr_seen) = (0, '', 0, 0);
my %count;

sub csv { my $v = shift // ''; $v =~ s/"/""/g; return qq("$v"); }

print join(',', qw(req_id part part_title section section_title subsection kind lead_in text source_line)), "\n";

while (my $line = <$fh>) {
    $n++;
    chomp $line;
    $line =~ s/\r$//;

    if ($line =~ /^```/) { $in_fence = !$in_fence; next; }
    next if $in_fence;

    if ($line =~ /^# PART (\d+)\s+—\s+(.*)$/) {
        ($part, $part_title, $lead, $sub) = ($1, $2, '', ''); next;
    }
    if ($line =~ /^## (\d+)\.\s+(.*)$/) {
        ($sec, $sec_title, $lead, $sub) = ($1, $2, '', ''); next;
    }
    if ($line =~ /^###\s+(.*)$/) { ($sub, $lead) = ($1, ''); next; }
    next if $line =~ /^#/;              # document title headings
    next if $line =~ /^\s*$/;
    next if $line =~ /^---\s*$/;

    my ($kind, $text);
    if ($line =~ /^\s*[-*]\s+(.*)$/)          { ($kind, $text) = ('bullet', $1); }
    elsif ($line =~ /^\s*\d+\.\s+(.*)$/)      { ($kind, $text) = ('numbered', $1); }
    elsif ($line =~ /^\|/) {
        if ($line =~ /^\|[\s|:-]+\|\s*$/) { $table_hdr_seen = 1; next; }   # separator row
        if (!$table_hdr_seen) { next; }                                     # header row
        my @cells = grep { length } map { s/^\s+|\s+$//gr } split /\|/, $line;
        ($kind, $text) = ('table_row', join(' — ', @cells));
    }
    else {
        $table_hdr_seen = 0;
        if ($line =~ /:\s*$/) { $lead = $line; next; }   # lead-in, e.g. "Support:"
        ($kind, $text) = ('statement', $line);
        $lead = '';
    }
    $table_hdr_seen = 0 unless $kind eq 'table_row';
    # The next line after a table header is the separator; a header is the first '|' row.
    $text =~ s/\*\*//g;

    my $key = sprintf('P%02d-S%02d', $part, $sec);
    my $id  = sprintf('%s-%03d', $key, ++$count{$key});
    print join(',', csv($id), $part, csv($part_title), $sec, csv($sec_title), csv($sub),
               $kind, csv($lead), csv($text), $n), "\n";
}
close $fh;
